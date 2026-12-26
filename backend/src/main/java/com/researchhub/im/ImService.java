package com.researchhub.im;

import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.document.DocumentRepository;
import com.researchhub.user.User;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 即时通讯的数据库事实与业务权限。好友关系、消息顺序和未读游标全部由服务端确定；
 * WebSocket 仅发送刷新通知，用户必须通过受控 HTTP 接口读取自己的会话。
 */
@Service
public class ImService {

  public record FriendRequest(String message) {}

  public record Respond(boolean accept, long revision) {}

  /** 提及关联实际成员编号及正文 UTF-16 范围，避免由昵称猜测提醒对象。 */
  public record Mention(long userId, int start, int end) {}

  public record Send(
    String clientKey,
    String kind,
    String body,
    Long quoteId,
    List<Mention> mentions
  ) {}

  public record Selection(List<Long> messageIds) {}

  /** merge 为空时兼容原先的逐条转发；为 true 时全部选中项生成一条聊天记录卡片。 */
  public record Forward(
    long targetConversationId,
    List<Long> messageIds,
    String clientKey,
    Boolean merge
  ) {}

  public record Read(long seq) {}

  public record Preferences(Boolean pinned, Boolean muted) {}

  private final JdbcTemplate db;
  private final ImPresence presence;
  private final String namespace;

  public ImService(
    JdbcTemplate db,
    ImPresence presence,
    @Value("${app.redis-prefix}") String namespace
  ) {
    this.db = db;
    this.presence = presence;
    this.namespace = namespace;
  }

  ApiException missing() {
    return new ApiException(404, "IM_NOT_FOUND", "成员、会话或消息不存在或无权访问");
  }

  ApiException bad(String message) {
    return new ApiException(400, "BAD_IM_REQUEST", message);
  }

  ApiException conflict(String message) {
    return new ApiException(409, "IM_STATE_CHANGED", message);
  }

  long number(Map<String, Object> row, String field) {
    return ((Number) row.get(field)).longValue();
  }

  String text(String input, int maximum) {
    String value = Objects.toString(input, "").strip();
    if (value.length() > maximum) throw bad("输入内容超过 " + maximum + " 字符");
    return value;
  }

  Map<String, Object> row(String sql, Object... args) {
    return db.queryForList(sql, args).stream().findFirst().orElseThrow(this::missing);
  }

  Map<String, Object> member(long id) {
    return row("SELECT id,nickname,avatar,status FROM app_user WHERE id=?", id);
  }

  boolean enabled(Map<String, Object> user) {
    return number(user, "status") == 1;
  }

  /** 对外只返回成员昵称、头像和在线状态，不暴露邮箱、凭据或内部认证字段。 */
  Map<String, Object> person(Map<String, Object> row) {
    long id = number(row, "id");
    var result = new LinkedHashMap<String, Object>();
    result.put("id", id);
    String name = Objects.toString(row.get("nickname"), "").strip();
    result.put("name", name.isEmpty() ? "成员 " + id : name);
    result.put("avatar", row.get("avatar"));
    result.put("enabled", enabled(row));
    result.put("online", enabled(row) && presence.online(id));
    return result;
  }

  private long low(long a, long b) {
    return Math.min(a, b);
  }

  private long high(long a, long b) {
    return Math.max(a, b);
  }

  List<Map<String, Object>> pair(User user, long peer, boolean lock) {
    return db.queryForList(
      "SELECT * FROM im_friend WHERE namespace=? AND low_user=? AND high_user=?" +
        (lock ? " FOR UPDATE" : ""),
      namespace,
      low(user.id, peer),
      high(user.id, peer)
    );
  }

  private Map<String, Object> friend(User user, long peer, boolean lock) {
    return pair(user, peer, lock).stream().findFirst().orElseThrow(this::missing);
  }

  private long peer(User user, Map<String, Object> relation) {
    return number(relation, "low_user") == user.id
      ? number(relation, "high_user")
      : number(relation, "low_user");
  }

  /** 关系状态按当前观察者方向转换，申请者/接收者不必在前端自行推断。 */
  private Map<String, Object> relationView(
    User user,
    Map<String, Object> peer,
    Map<String, Object> relation
  ) {
    var view = new LinkedHashMap<String, Object>();
    view.put("member", person(peer));
    String status = relation == null ? "NONE" : relation.get("status").toString();
    if (status.equals("PENDING")) status =
      number(relation, "requested_by") == user.id ? "OUTGOING" : "INCOMING";
    view.put("state", status);
    view.put("revision", relation == null ? 0 : number(relation, "revision"));
    view.put("requestMessage", relation == null ? "" : relation.get("request_text"));
    view.put("updatedAt", relation == null ? null : relation.get("updated_at"));
    Long conversation =
      relation == null
        ? null
        : db
            .queryForList(
              "SELECT id FROM im_conversation WHERE friend_id=? AND namespace=?",
              Long.class,
              relation.get("id"),
              namespace
            )
            .stream()
            .findFirst()
            .orElse(null);
    view.put("conversationId", conversation);
    return view;
  }

  public Map<String, Object> relation(User user, long peer) {
    if (user.id == peer) throw bad("请选择其他成员");
    var target = member(peer);
    var r = pair(user, peer, false).stream().findFirst().orElse(null);
    if (!enabled(target) && r == null) throw missing();
    return relationView(user, target, r);
  }

  /** 昵称搜索（也支持准确成员编号），只列出已启用的其他成员。 */
  public List<Map<String, Object>> search(User user, String input) {
    String term = text(input, 80);
    if (term.isEmpty()) return List.of();
    return db
      .queryForList(
        "SELECT id,nickname,avatar,status FROM app_user WHERE status=1 AND id<>? AND (LOCATE(?,nickname)>0 OR CAST(id AS CHAR)=?) ORDER BY id LIMIT 30",
        user.id,
        term,
        term
      )
      .stream()
      .map(target ->
        relationView(
          user,
          target,
          pair(user, number(target, "id"), false).stream().findFirst().orElse(null)
        )
      )
      .toList();
  }

  /** 统一成员对主键和行锁，使双方同时申请时只产生一份待确认关系。 */
  @Transactional
  public Map<String, Object> request(User user, long peer, FriendRequest input) {
    if (user.id == peer) throw bad("不能添加自己为好友");
    var target = member(peer);
    if (!enabled(target)) throw missing();
    String message = text(input.message(), 200);
    int inserted = db.update(
      "INSERT IGNORE INTO im_friend(namespace,low_user,high_user,requested_by,status,request_text) VALUES(?,?,?,?,'PENDING',?)",
      namespace,
      low(user.id, peer),
      high(user.id, peer),
      user.id,
      message
    );
    var relation = friend(user, peer, true);
    String status = relation.get("status").toString();
    if (inserted == 0 && !Set.of("PENDING", "FRIENDS").contains(status)) {
      db.update(
        "UPDATE im_friend SET status='PENDING',requested_by=?,request_text=?,revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
        user.id,
        message,
        relation.get("id")
      );
      changed(user.id, peer);
    } else if (inserted == 1) changed(user.id, peer);
    // 并发插入后使用锁定读，避免事务较早的快照看不到对方刚提交的同一关系。
    return relationView(user, target, friend(user, peer, true));
  }

  /** 接收者确认指定修订的申请；建立会话、两条成员记录与通知全部在同一事务完成。 */
  @Transactional
  public Map<String, Object> respond(User user, long peer, Respond input) {
    var relation = friend(user, peer, true);
    if (number(relation, "requested_by") == user.id) throw conflict("请等待对方处理好友申请");
    String next = input.accept() ? "FRIENDS" : "REJECTED";
    if (
      number(relation, "revision") == input.revision() + 1 && next.equals(relation.get("status"))
    ) return relation(user, peer);
    if (
      !"PENDING".equals(relation.get("status")) || number(relation, "revision") != input.revision()
    ) throw conflict("好友申请已改变，请刷新");
    if (input.accept() && !enabled(member(peer))) throw missing();
    db.update(
      "UPDATE im_friend SET status=?,revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
      next,
      relation.get("id")
    );
    if (input.accept()) {
      db.update(
        "INSERT IGNORE INTO im_conversation(namespace,friend_id) VALUES(?,?)",
        namespace,
        relation.get("id")
      );
      long conversation = db.queryForObject(
        "SELECT id FROM im_conversation WHERE friend_id=?",
        Long.class,
        relation.get("id")
      );
      db.update(
        "INSERT IGNORE INTO im_conversation_member(conversation_id,user_id) VALUES(?,?),(?,?)",
        conversation,
        user.id,
        conversation,
        peer
      );
    }
    changed(user.id, peer);
    return relation(user, peer);
  }

  /** 删除好友或撤回本人申请，原有会话的历史仍可由双方读取。 */
  @Transactional
  public Map<String, Object> remove(User user, long peer, long revision) {
    var relation = friend(user, peer, true);
    String status = relation.get("status").toString();
    if (Set.of("REMOVED", "CANCELLED").contains(status)) return relation(user, peer);
    if (number(relation, "revision") != revision) throw conflict("好友关系已改变，请刷新");
    String next;
    if (status.equals("FRIENDS")) next = "REMOVED";
    else if (status.equals("PENDING") && number(relation, "requested_by") == user.id) next =
      "CANCELLED";
    else throw conflict("当前关系无法执行此操作");
    db.update(
      "UPDATE im_friend SET status=?,revision=revision+1,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
      next,
      relation.get("id")
    );
    changed(user.id, peer);
    return relation(user, peer);
  }

  /** 会话入口首先检查成员关系；任何知道会话编号的其他用户都无法读取消息。 */
  Map<String, Object> conversation(User user, long id, boolean lock) {
    return row(
      "SELECT c.*,f.low_user,f.high_user,f.status,m.read_seq,m.pinned,m.muted,m.joined_seq FROM im_conversation_member m JOIN im_conversation c ON c.id=m.conversation_id LEFT JOIN im_friend f ON f.id=c.friend_id WHERE c.namespace=? AND c.id=? AND m.user_id=?" +
        (lock ? " FOR UPDATE" : ""),
      namespace,
      id,
      user.id
    );
  }

  /** 群聊没有好友外键；原来的私聊会话仍使用已有关系。 */
  boolean isGroup(Map<String, Object> conversation) {
    return conversation.get("friend_id") == null;
  }

  /** 群资料只返回头像访问地址，不读取实际图片字节，避免列表加载大字段。 */
  Map<String, Object> groupInfo(long id) {
    var group = row(
      "SELECT conversation_id,owner_id,name,remark,revision,avatar IS NOT NULL AS has_avatar FROM im_group WHERE conversation_id=?",
      id
    );
    var result = new LinkedHashMap<String, Object>();
    result.put("id", id);
    result.put("ownerId", number(group, "owner_id"));
    result.put("name", group.get("name"));
    result.put("remark", group.get("remark"));
    result.put("revision", number(group, "revision"));
    result.put(
      "avatar",
      Boolean.TRUE.equals(group.get("has_avatar")) ||
        (group.get("has_avatar") instanceof Number n && n.intValue() != 0)
        ? "/api/im/groups/" + id + "/avatar?v=" + group.get("revision")
        : null
    );
    result.put(
      "memberCount",
      db.queryForObject(
        "SELECT COUNT(*) FROM im_conversation_member WHERE conversation_id=?",
        Long.class,
        id
      )
    );
    return result;
  }

  /** 会话的所有成员都接收通用刷新通知，消息正文始终通过带权限的 HTTP 接口读取。 */
  long[] participants(long id) {
    return db
      .queryForList(
        "SELECT user_id FROM im_conversation_member WHERE conversation_id=?",
        Long.class,
        id
      )
      .stream()
      .mapToLong(Long::longValue)
      .toArray();
  }

  /**
   * 未读提及仍属于普通消息，按当前成员的已读及入群游标计算。
   * 撤回、本人删除、离群或重新入群均会使旧提醒失效。
   */
  private static final String UNREAD_MENTIONS =
    " FROM im_message_mention mt JOIN im_message msg ON msg.id=mt.message_id " +
    "JOIN im_conversation_member cm ON cm.conversation_id=msg.conversation_id AND cm.user_id=mt.user_id " +
    "JOIN im_conversation c ON c.id=msg.conversation_id WHERE c.namespace=? AND mt.user_id=? " +
    "AND msg.seq>GREATEST(cm.read_seq,cm.joined_seq) AND msg.recalled_at IS NULL " +
    "AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=mt.user_id)";

  private Map<String, Object> conversationView(User user, Map<String, Object> c) {
    long id = number(c, "id"),
      read = number(c, "read_seq");
    boolean group = isGroup(c);
    var result = new LinkedHashMap<String, Object>();
    result.put("id", id);
    result.put("type", group ? "GROUP" : "DIRECT");
    if (group) {
      result.put("group", groupInfo(id));
      result.put(
        "mentionCount",
        db.queryForObject(
          "SELECT COUNT(DISTINCT msg.id)" + UNREAD_MENTIONS + " AND c.id=?",
          Long.class,
          namespace,
          user.id,
          id
        )
      );
      result.put("canSend", true);
      result.put("peerReadSeq", 0);
    } else {
      long other = peer(user, c);
      var target = member(other);
      result.put("member", person(target));
      result.put("canSend", "FRIENDS".equals(c.get("status")) && enabled(target));
      result.put(
        "peerReadSeq",
        db.queryForObject(
          "SELECT read_seq FROM im_conversation_member WHERE conversation_id=? AND user_id=?",
          Long.class,
          id,
          other
        )
      );
    }
    result.put("lastSeq", number(c, "last_seq"));
    result.put("readSeq", read);
    result.put("joinedSeq", number(c, "joined_seq"));
    result.put(
      "unread",
      db.queryForObject(
        "SELECT COUNT(*) FROM im_message msg WHERE conversation_id=? AND seq>? AND sender_id<>? AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=?)",
        Long.class,
        id,
        Math.max(read, number(c, "joined_seq")),
        user.id,
        user.id
      )
    );
    result.put("pinned", c.get("pinned"));
    result.put("muted", c.get("muted"));
    result.put("updatedAt", c.get("updated_at"));
    var last = db.queryForList(
      "SELECT msg.* FROM im_message msg WHERE conversation_id=? AND seq>? AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=?) ORDER BY seq DESC LIMIT 1",
      id,
      c.get("joined_seq"),
      user.id
    );
    result.put("lastMessage", last.isEmpty() ? null : messageView(user, last.get(0), group));
    return result;
  }

  public Map<String, Object> overview(User user) {
    var relations = db
      .queryForList(
        "SELECT * FROM im_friend WHERE namespace=? AND (low_user=? OR high_user=?) AND status IN ('FRIENDS','PENDING','REJECTED','CANCELLED') ORDER BY updated_at DESC",
        namespace,
        user.id,
        user.id
      )
      .stream()
      .map(r -> relationView(user, member(peer(user, r)), r))
      .toList();
    var conversations = db
      .queryForList(
        "SELECT c.*,f.low_user,f.high_user,f.status,m.read_seq,m.pinned,m.muted,m.joined_seq FROM im_conversation_member m JOIN im_conversation c ON c.id=m.conversation_id LEFT JOIN im_friend f ON f.id=c.friend_id WHERE c.namespace=? AND m.user_id=? ORDER BY m.pinned DESC,c.updated_at DESC,c.id DESC",
        namespace,
        user.id
      )
      .stream()
      .map(c -> conversationView(user, c))
      .toList();
    return Map.of("relations", relations, "conversations", conversations);
  }

  /** 角标统计轻量查询；免打扰群的普通消息不计入导航角标，被明确提及的未读消息仍提醒本人。 */
  public Map<String, Object> badge(User user) {
    long unread = db.queryForObject(
      "SELECT COUNT(*) FROM im_message msg JOIN im_conversation_member m ON m.conversation_id=msg.conversation_id JOIN im_conversation c ON c.id=m.conversation_id WHERE c.namespace=? AND m.user_id=? AND (m.muted=FALSE OR (msg.recalled_at IS NULL AND EXISTS(SELECT 1 FROM im_message_mention mt WHERE mt.message_id=msg.id AND mt.user_id=m.user_id))) AND msg.seq>GREATEST(m.read_seq,m.joined_seq) AND msg.sender_id<>? AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=?)",
      Long.class,
      namespace,
      user.id,
      user.id,
      user.id
    );
    long requests = db.queryForObject(
      "SELECT COUNT(*) FROM im_friend f JOIN app_user u ON u.id=f.requested_by AND u.status=1 WHERE f.namespace=? AND f.status='PENDING' AND (f.low_user=? OR f.high_user=?) AND f.requested_by<>?",
      Long.class,
      namespace,
      user.id,
      user.id,
      user.id
    );
    long mentions = db.queryForObject(
      "SELECT COUNT(DISTINCT msg.id)" + UNREAD_MENTIONS,
      Long.class,
      namespace,
      user.id
    );
    // 提醒只返回群名、发送者和消息编号，不在全局通知中暴露聊天正文。
    var mentionNotices = db.queryForList(
      "SELECT DISTINCT msg.id AS messageId,c.id AS conversationId,msg.seq," +
        "(SELECT name FROM im_group WHERE conversation_id=c.id) AS groupName," +
        "(SELECT COALESCE(NULLIF(TRIM(nickname),''),CONCAT('成员 ',id)) FROM app_user WHERE id=msg.sender_id) AS senderName" +
        UNREAD_MENTIONS +
        " ORDER BY msg.id DESC LIMIT 30",
      namespace,
      user.id
    );
    return Map.of(
      "unread",
      unread,
      "requests",
      requests,
      "mentions",
      mentions,
      "mentionNotices",
      mentionNotices
    );
  }

  /** 仅接受公开源的引用编号。每次显示卡片都查询当前可见性，撤回后只显示失效提示。 */
  private List<Map<String, Object>> publicSources(User user, String kind, String query, Long id) {
    if (kind.equals("DOCUMENT")) {
      if (id != null) return db.queryForList(
        "SELECT d.id,d.title FROM document d WHERE d.id=? AND d.visibility='PUBLIC' AND d.status='ACTIVE' AND " +
          DocumentRepository.publicAudienceSql("?", "?"),
        id,
        user.role,
        user.id
      );
      return db.queryForList(
        "SELECT d.id,d.title FROM document d WHERE d.visibility='PUBLIC' AND d.status='ACTIVE' AND LOCATE(?,d.title)>0 AND " +
          DocumentRepository.publicAudienceSql("?", "?") +
          " ORDER BY d.id DESC LIMIT 30",
        query,
        user.role,
        user.id
      );
    }
    if (kind.equals("POST")) {
      if (id != null) return db.queryForList(
        "SELECT p.id,p.title FROM community_post p JOIN app_user u ON u.id=p.author_id AND u.status=1 WHERE p.namespace=? AND p.id=? AND p.visibility='PUBLIC' AND p.hidden=FALSE AND p.deleted=FALSE",
        namespace,
        id
      );
      return db.queryForList(
        "SELECT p.id,p.title FROM community_post p JOIN app_user u ON u.id=p.author_id AND u.status=1 WHERE p.namespace=? AND p.visibility='PUBLIC' AND p.hidden=FALSE AND p.deleted=FALSE AND LOCATE(?,p.title)>0 ORDER BY p.publish_seq DESC LIMIT 30",
        namespace,
        query
      );
    }
    throw bad("请选择公开文档或公开笔记");
  }

  public List<Map<String, Object>> shareOptions(User user, String kind, String query) {
    return publicSources(user, kind, text(query, 100), null);
  }

  private Map<String, Object> messageView(User user, Map<String, Object> message, boolean group) {
    var view = new LinkedHashMap<String, Object>();
    for (String field : List.of("id", "seq", "sender_id", "client_key", "kind", "created_at"))
      view.put(field, message.get(field));
    // 群聊中按真实发送者展示姓名与头像，保留原私聊的返回结构。
    if (group) view.put("sender", person(member(number(message, "sender_id"))));
    // 撤回消息仍参与正常分页和会话摘要，但不再向客户端返回原正文、附件或引用。
    if (message.get("recalled_at") != null) {
      view.put("recalled", true);
      return view;
    }
    String kind = message.get("kind").toString(),
      body = message.get("body").toString();
    if (kind.equals("TEXT")) {
      view.put("text", body);
      if (body.startsWith("通话录制-") && !db.queryForList(
        "SELECT 1 FROM im_recording_part WHERE message_id=? LIMIT 1", message.get("id")
      ).isEmpty()) view.put("recording", true);
      if (group) {
        var mentions = messageMentions(number(message, "id"));
        if (!mentions.isEmpty()) view.put("mentions", mentions);
      }
    } else if (kind.equals("IMAGE")) view.put("imageUrl", "/api/im/images/" + message.get("id"));
    else if (kind.equals("MERGED")) view.put("merged", mergedSummary(user, number(message, "id")));
    else if (kind.equals("CALL")) view.put(
      "call",
      callSummary(user, message, Long.parseLong(body), group)
    );
    else {
      var source = publicSources(user, kind, "", Long.parseLong(body));
      view.put("share", source.isEmpty() ? null : source.get(0));
    }
    view.put("forwarded", message.get("forwarded"));
    if (message.get("quote_id") != null) {
      view.put(
        "quote",
        quoteView(user, number(message, "conversation_id"), number(message, "quote_id"))
      );
    }
    return view;
  }

  /** 正文范围和实际成员编号一起返回，前端只高亮经过保存的提及内容。 */
  private List<Map<String, Object>> messageMentions(long messageId) {
    return db.queryForList(
      "SELECT DISTINCT CASE WHEN all_members THEN 0 ELSE user_id END AS userId,start_offset AS `start`,end_offset AS `end` FROM im_message_mention WHERE message_id=? ORDER BY start_offset",
      messageId
    );
  }

  /** 只返回聊天气泡需要的条目数和前三条短摘要，完整记录在打开卡片时读取。 */
  private Map<String, Object> mergedSummary(User user, long messageId) {
    long count = db.queryForObject(
      "SELECT COUNT(*) FROM im_merged_item WHERE message_id=?",
      Long.class,
      messageId
    );
    var preview = db
      .queryForList(
        "SELECT sender_name,kind,body FROM im_merged_item WHERE message_id=? ORDER BY item_position LIMIT 3",
        messageId
      )
      .stream()
      .map(item -> {
        String kind = item.get("kind").toString();
        String body = item.get("body").toString();
        String summary = switch (kind) {
          case "TEXT" -> body;
          case "IMAGE" -> "[图片]";
          default -> {
            var sources = publicSources(user, kind, "", Long.parseLong(body));
            yield sources.isEmpty()
              ? "[分享已失效]"
              : (kind.equals("DOCUMENT") ? "[公开文档] " : "[社区笔记] ") +
                sources.get(0).get("title");
          }
        };
        int length = summary.codePointCount(0, summary.length());
        if (length > 100) summary = summary.substring(0, summary.offsetByCodePoints(0, 100)) + "…";
        return Map.of("senderName", item.get("sender_name"), "text", summary);
      })
      .toList();
    return Map.of("count", count, "preview", preview);
  }

  /**
   * 记录详情和其中的图片采用目标消息的访问范围。新入群之前的记录、已经离群和
   * 本人已删除的卡片都不能通过猜测编号访问，发送者所在的原会话不会暴露给接收者。
   */
  private List<Map<String, Object>> readableMergedItems(
    User user,
    long messageId,
    Integer position
  ) {
    var rows = db.queryForList(
      "SELECT i.*, u.avatar AS sender_avatar FROM im_merged_item i " +
        "JOIN im_message msg ON msg.id=i.message_id AND msg.kind='MERGED' AND msg.recalled_at IS NULL " +
        "LEFT JOIN app_user u ON u.id=i.sender_id AND u.status=1 " +
        "JOIN im_conversation c ON c.id=msg.conversation_id JOIN im_conversation_member m ON m.conversation_id=c.id " +
        "WHERE c.namespace=? AND msg.id=? AND m.user_id=? AND msg.seq>m.joined_seq " +
        "AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=m.user_id)" +
        (position == null ? "" : " AND i.item_position=? AND i.kind='IMAGE'") +
        " ORDER BY i.item_position",
      position == null
        ? new Object[] { namespace, messageId, user.id }
        : new Object[] { namespace, messageId, user.id, position }
    );
    if (rows.isEmpty()) throw missing();
    return rows;
  }

  /** 详情中的公开笔记和文档继续实时核查公开状态，撤回后只展示失效提示。 */
  public List<Map<String, Object>> mergedDetail(User user, long messageId) {
    var items = new ArrayList<Map<String, Object>>();
    for (var row : readableMergedItems(user, messageId, null)) {
      var item = new LinkedHashMap<String, Object>();
      String kind = row.get("kind").toString();
      String body = row.get("body").toString();
      item.put("position", row.get("item_position"));
      item.put("senderName", row.get("sender_name"));
      // 头像随个人资料实时读取。历史姓名仍采用消息转发时的快照。
      item.put("senderAvatar", row.get("sender_avatar"));
      item.put("sentAt", row.get("sent_at"));
      item.put("kind", kind);
      if (kind.equals("TEXT")) item.put("text", body);
      else if (kind.equals("IMAGE")) item.put(
        "imageUrl",
        "/api/im/merged-messages/" + messageId + "/images/" + row.get("item_position")
      );
      else {
        var resources = publicSources(user, kind, "", Long.parseLong(body));
        item.put("share", resources.isEmpty() ? null : resources.get(0));
      }
      items.add(item);
    }
    return items;
  }

  /** 仅返回经过目标会话权限校验的图片存储键，磁盘路径不会直接返回给前端。 */
  public String mergedImageFile(User user, long messageId, int position) {
    return readableMergedItems(user, messageId, position).get(0).get("body").toString();
  }

  /**
   * 引用只显示同一会话中本人仍有权查看的原消息摘要。
   * 新入群成员看不到入群前消息，个人删除或资源撤回后引用卡片也会失效。
   */
  private Map<String, Object> quoteView(User user, long conversation, long quoteId) {
    var quote = new LinkedHashMap<String, Object>();
    quote.put("id", quoteId);
    var rows = db.queryForList(
      "SELECT msg.* FROM im_message msg JOIN im_conversation_member m ON m.conversation_id=msg.conversation_id AND m.user_id=? WHERE msg.conversation_id=? AND msg.id=? AND msg.seq>m.joined_seq AND msg.recalled_at IS NULL AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=m.user_id)",
      user.id,
      conversation,
      quoteId
    );
    if (rows.isEmpty()) {
      quote.put("unavailable", true);
      return quote;
    }
    var original = rows.get(0);
    String kind = original.get("kind").toString();
    String body = original.get("body").toString();
    String summary = switch (kind) {
      case "TEXT" -> body;
      case "IMAGE" -> "[图片]";
      case "CALL" -> "[通话记录]";
      case "MERGED" -> "[聊天记录]";
      default -> {
        var sources = publicSources(user, kind, "", Long.parseLong(body));
        yield sources.isEmpty()
          ? "[分享已失效]"
          : "[" +
            (kind.equals("DOCUMENT") ? "公开文档" : "社区笔记") +
            "] " +
            sources.get(0).get("title");
      }
    };
    quote.put("senderName", person(member(number(original, "sender_id"))).get("name"));
    quote.put("kind", kind);
    // 摘要限制长度，避免长消息引用使气泡和会话同步数据无限增大。
    quote.put("text", summary.length() > 160 ? summary.substring(0, 160) + "…" : summary);
    return quote;
  }

  /**
   * 同一通话记录按阅读者的实际接听情况展示。只有本次受邀且从未接听的成员
   * 会看到未接来电状态；其他群成员看到公共通话结果，音视频和共享画面不会保存在消息中。
   */
  private Map<String, Object> callSummary(
    User user,
    Map<String, Object> message,
    long callId,
    boolean group
  ) {
    var call = row(
      "SELECT vc.initiator_id,vc.connected_at,vc.ended_at,vc.media_mode,vc.screen_shared,COALESCE(TIMESTAMPDIFF(SECOND,vc.connected_at,vc.ended_at),0) AS duration_seconds,vm.user_id AS invited_user,vm.joined_at,vm.state FROM im_voice_call vc LEFT JOIN im_voice_member vm ON vm.call_id=vc.id AND vm.user_id=? WHERE vc.id=? AND vc.conversation_id=? AND vc.status='ENDED'",
      user.id,
      callId,
      message.get("conversation_id")
    );
    boolean initiated = number(call, "initiator_id") == user.id;
    boolean invited = call.get("invited_user") != null;
    boolean declined = "DECLINED".equals(call.get("state"));
    boolean missed = invited && !initiated && call.get("joined_at") == null && !declined;
    long participants = db.queryForObject(
      "SELECT COUNT(*) FROM im_voice_member WHERE call_id=? AND joined_at IS NOT NULL",
      Long.class,
      callId
    );
    boolean otherDeclined =
      !group &&
      db.queryForObject(
        "SELECT COUNT(*) FROM im_voice_member WHERE call_id=? AND user_id<>? AND state='DECLINED'",
        Long.class,
        callId,
        user.id
      ) > 0;
    var result = new LinkedHashMap<String, Object>();
    result.put("id", callId);
    result.put("group", group);
    result.put("connected", call.get("connected_at") != null);
    result.put("durationSeconds", Math.max(0, number(call, "duration_seconds")));
    result.put("initiatedByMe", initiated);
    result.put("missed", missed);
    result.put("declined", declined);
    result.put("otherDeclined", otherDeclined);
    result.put("participantCount", participants);
    result.put("mode", call.get("media_mode"));
    result.put("screenShared", call.get("screen_shared"));
    // 只有实际接听过本次通话的成员才获得纪要入口，其他群成员仍可看普通通话记录。
    if (call.get("joined_at") != null) result.put(
      "hasMinutes",
      db.queryForObject(
        "SELECT COUNT(*) FROM im_meeting_minutes WHERE call_id=?",
        Long.class,
        callId
      ) > 0
    );
    return result;
  }

  /** 发送后复用当前顺序号获取增量；向上阅读使用 before 游标，避免按 offset 翻页出现重叠。 */
  public List<Map<String, Object>> messages(
    User user,
    long id,
    Long before,
    Long after,
    String search,
    int size
  ) {
    var c = conversation(user, id, false);
    if (
      size < 1 ||
      size > 100 ||
      (before != null && after != null) ||
      (before != null && before < 1) ||
      (after != null && after < 0)
    ) throw bad("消息分页参数无效");
    String term = text(search, 100);
    String condition = term.isEmpty()
      ? ""
      : " AND msg.kind='TEXT' AND msg.recalled_at IS NULL AND LOCATE(?,msg.body)>0";
    long bound = after != null ? after : before == null ? Long.MAX_VALUE : before;
    var args = new ArrayList<Object>(List.of(user.id, id, bound));
    if (!term.isEmpty()) args.add(term);
    args.add(size);
    var rows = db.queryForList(
      "SELECT msg.* FROM im_message msg JOIN im_conversation_member m ON m.conversation_id=msg.conversation_id AND m.user_id=? WHERE msg.conversation_id=? AND msg.seq>m.joined_seq AND msg.seq" +
        (after != null ? ">" : "<") +
        "?" +
        condition +
        " AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=m.user_id)" +
        " ORDER BY seq " +
        (after != null ? "ASC" : "DESC") +
        " LIMIT ?",
      args.toArray()
    );
    if (after == null) Collections.reverse(rows);
    return rows
      .stream()
      .map(message -> messageView(user, message, isGroup(c)))
      .toList();
  }

  @Transactional
  public Map<String, Object> send(User user, long id, Send input) {
    String kind = Objects.toString(input.kind(), "");
    String body = text(input.body(), 4000);
    if (body.isEmpty()) throw bad("请输入消息");
    if (!Set.of("TEXT", "DOCUMENT", "POST").contains(kind)) throw bad("消息类型无效");
    if (!kind.equals("TEXT")) {
      try {
        body = Long.toString(Long.parseLong(body));
      } catch (NumberFormatException e) {
        throw bad("分享来源编号无效");
      }
    }
    List<Mention> mentions = normalizeMentions(input, kind, body);
    return store(
      user,
      id,
      input.clientKey(),
      kind,
      body,
      AuthService.hash(
        kind +
          "\n" +
          body +
          quoteHash(input.quoteId()) +
          (mentions.isEmpty() ? "" : "\nmentions:" + mentions)
      ),
      input.quoteId(),
      false,
      List.of(),
      mentions
    );
  }

  /**
   * 按正文顺序整理提及范围，使请求指纹对重复请求保持稳定。
   * 原有发送接口会去除首尾空白，因此相应换算输入文字与保存正文的偏移。
   */
  private List<Mention> normalizeMentions(Send input, String kind, String body) {
    if (input.mentions() == null || input.mentions().isEmpty()) return List.of();
    if (!"TEXT".equals(kind) || input.mentions().size() > 50) throw bad(
      "仅文字消息支持最多50处提及"
    );
    int leading = input.body().length() - input.body().stripLeading().length();
    var mentions = new ArrayList<Mention>();
    for (var mention : input.mentions()) {
      if (
        mention == null ||
        mention.userId() < 0 ||
        mention.start() < leading ||
        mention.end() <= mention.start() ||
        mention.end() > leading + body.length()
      ) throw bad("提及成员或正文范围无效");
      mentions.add(
        new Mention(mention.userId(), mention.start() - leading, mention.end() - leading)
      );
    }
    mentions.sort(Comparator.comparingInt(Mention::start));
    int previousEnd = 0;
    for (var mention : mentions) {
      if (mention.start() < previousEnd || body.charAt(mention.start()) != '@') throw bad(
        "提及文字范围无效"
      );
      previousEnd = mention.end();
    }
    return mentions;
  }

  /** 会话已加锁时再次校验成员身份、启用状态和实际昵称，拒绝伪造提醒对象。 */
  private void validateMentions(
    User user,
    Map<String, Object> conversation,
    String body,
    List<Mention> mentions
  ) {
    if (mentions.isEmpty()) return;
    if (!isGroup(conversation)) throw bad("仅群聊支持提及成员");
    long id = number(conversation, "id");
    for (var mention : mentions) {
      if (mention.userId() == 0) {
        var group = row("SELECT owner_id FROM im_group WHERE conversation_id=? FOR UPDATE", id);
        if (number(group, "owner_id") != user.id) throw new ApiException(
          403,
          "GROUP_OWNER_REQUIRED",
          "只有当前群主可以@全体成员"
        );
        if (!body.substring(mention.start(), mention.end()).equals("@全体成员")) throw bad(
          "全体成员提及文字无效"
        );
        continue;
      }
      if (mention.userId() == user.id) throw bad("请选择其他群成员");
      var rows = db.queryForList(
        "SELECT u.id,u.nickname FROM im_conversation_member cm JOIN app_user u ON u.id=cm.user_id WHERE cm.conversation_id=? AND cm.user_id=? AND u.status=1",
        id,
        mention.userId()
      );
      if (rows.isEmpty()) throw conflict("被提及成员已不在当前群聊或账号不可用，请重新选择");
      var member = rows.get(0);
      String name = Objects.toString(member.get("nickname"), "").strip();
      if (name.isEmpty()) name = "成员 " + mention.userId();
      if (!body.substring(mention.start(), mention.end()).equals("@" + name)) throw conflict(
        "提及文字或成员昵称已变化，请重新选择"
      );
    }
  }

  /** 图片上传服务内部使用的结果，存储键独立于对外消息响应。 */
  record ImageSend(Map<String, Object> message, String storageKey) {}

  /** 上传服务使用图片内容摘要作为请求指纹，同一客户端键重传同一图片时复用原消息。 */
  @Transactional
  public ImageSend sendImage(
    User user,
    long id,
    String key,
    String filename,
    String hash,
    Long quoteId
  ) {
    var message = store(
      user,
      id,
      key,
      "IMAGE",
      filename,
      quoteId == null ? hash : AuthService.hash(hash + quoteHash(quoteId)),
      quoteId,
      false
    );
    // 在发送事务的会话锁内读取真正绑定的存储键。提交后的撤回不能影响上传文件清理。
    String storageKey = row("SELECT body FROM im_message WHERE id=?", message.get("id"))
      .get("body")
      .toString();
    return new ImageSend(message, storageKey);
  }

  /** 无引用的旧客户端保持原有请求指纹，带引用的重试必须指向同一条原消息。 */
  private String quoteHash(Long quoteId) {
    return quoteId == null ? "" : "\nquote:" + quoteId;
  }

  private Map<String, Object> store(
    User user,
    long id,
    String key,
    String kind,
    String body,
    String hash,
    Long quoteId,
    boolean forwarded
  ) {
    return store(user, id, key, kind, body, hash, quoteId, forwarded, List.of());
  }

  /**
   * 普通发送与合并转发共用会话锁、顺序号、幂等键和通知机制。
   * 合并条目与父消息在同一个事务中持久化，因此不会出现缺少内容的半张卡片。
   */
  private Map<String, Object> store(
    User user,
    long id,
    String key,
    String kind,
    String body,
    String hash,
    Long quoteId,
    boolean forwarded,
    List<Map<String, Object>> mergedItems
  ) {
    return store(user, id, key, kind, body, hash, quoteId, forwarded, mergedItems, List.of());
  }

  private Map<String, Object> store(
    User user,
    long id,
    String key,
    String kind,
    String body,
    String hash,
    Long quoteId,
    boolean forwarded,
    List<Map<String, Object>> mergedItems,
    List<Mention> mentions
  ) {
    if (key == null || !key.matches("[A-Za-z0-9_-]{8,80}")) throw bad("客户端消息标识无效");
    var c = conversation(user, id, true);
    var old = db.queryForList(
      "SELECT * FROM im_message WHERE conversation_id=? AND sender_id=? AND client_key=?",
      id,
      user.id,
      key
    );
    if (!old.isEmpty()) {
      var existing = old.get(0);
      if (
        !hash.equals(existing.get("request_hash")) || !kind.equals(existing.get("kind"))
      ) throw conflict("同一消息标识对应不同内容");
      if (number(existing, "seq") <= number(c, "joined_seq")) throw conflict(
        "消息属于此前的入群记录，请重新发送"
      );
      if (
        !db
          .queryForList(
            "SELECT message_id FROM im_message_hidden WHERE user_id=? AND message_id=?",
            user.id,
            existing.get("id")
          )
          .isEmpty()
      ) throw conflict("消息已从聊天记录删除");
      if (existing.get("recalled_at") != null) throw conflict("消息已撤回，请重新发送");
      return messageView(user, existing, isGroup(c));
    }
    if (
      !isGroup(c) && (!"FRIENDS".equals(c.get("status")) || !enabled(member(peer(user, c))))
    ) throw conflict("当前好友关系无法发送消息");
    if (
      Set.of("DOCUMENT", "POST").contains(kind) &&
      publicSources(user, kind, "", Long.parseLong(body)).isEmpty()
    ) throw missing();
    if (
      quoteId != null && visibleMessage(user, c, quoteId, false).get("recalled_at") != null
    ) throw conflict("原消息已撤回，无法引用");
    validateMentions(user, c, body, mentions);
    // 锁住会话及好友关系，再分配下一个序号，确保并发发送有稳定的顺序。
    long seq = number(c, "last_seq") + 1;
    db.update(
      "INSERT INTO im_message(conversation_id,seq,sender_id,client_key,kind,body,request_hash,quote_id,forwarded) VALUES(?,?,?,?,?,?,?,?,?)",
      id,
      seq,
      user.id,
      key,
      kind,
      body,
      hash,
      quoteId,
      forwarded
    );
    db.update(
      "UPDATE im_conversation SET last_seq=?,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
      seq,
      id
    );
    var created = row("SELECT * FROM im_message WHERE conversation_id=? AND seq=?", id, seq);
    for (int i = 0; i < mergedItems.size(); i++) {
      var item = mergedItems.get(i);
      db.update(
        "INSERT INTO im_merged_item(message_id,item_position,sender_id,sender_name,sent_at,kind,body) VALUES(?,?,?,?,?,?,?)",
        created.get("id"),
        i + 1,
        item.get("sender_id"),
        item.get("sender_name"),
        item.get("sent_at"),
        item.get("kind"),
        item.get("body")
      );
    }
    // 提及在消息事务内写入，通过同一 WebSocket 变更通知触发目标成员的提醒刷新。
    for (var mention : mentions) {
      if (mention.userId() == 0) {
        // 发送时展开全体成员；之后新入群的成员不会收到此前的全体提醒。
        int count = db.update(
          "INSERT INTO im_message_mention(message_id,start_offset,end_offset,user_id,all_members) " +
            "SELECT ?,?,?,cm.user_id,TRUE FROM im_conversation_member cm JOIN app_user u ON u.id=cm.user_id " +
            "WHERE cm.conversation_id=? AND cm.user_id<>? AND u.status=1",
          created.get("id"),
          mention.start(),
          mention.end(),
          id,
          user.id
        );
        if (count == 0) db.update(
          "INSERT INTO im_message_mention(message_id,start_offset,end_offset,user_id,all_members) VALUES(?,?,?,0,TRUE)",
          created.get("id"),
          mention.start(),
          mention.end()
        );
      } else db.update(
        "INSERT INTO im_message_mention(message_id,start_offset,end_offset,user_id) VALUES(?,?,?,?)",
        created.get("id"),
        mention.start(),
        mention.end(),
        mention.userId()
      );
    }
    // 发送动作不能标记对方此前发来的未读消息，已读游标由前端实际阅读后提交。
    changed(participants(id));
    return messageView(user, created, isGroup(c));
  }

  /** 所有消息操作共用成员可见范围：禁止操作别人的会话及入群前的消息。 */
  private Map<String, Object> visibleMessage(
    User user,
    Map<String, Object> conversation,
    long messageId,
    boolean includeHidden
  ) {
    return row(
      "SELECT msg.* FROM im_message msg WHERE msg.conversation_id=? AND msg.id=? AND msg.seq>?" +
        (includeHidden
          ? ""
          : " AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=?)"),
      includeHidden
        ? new Object[] { conversation.get("id"), messageId, conversation.get("joined_seq") }
        : new Object[] {
            conversation.get("id"),
            messageId,
            conversation.get("joined_seq"),
            user.id,
          }
    );
  }

  /** 多选统一限制为50条并检查编号，避免一次请求无限制读取和写入。 */
  private List<Long> selectedMessages(List<Long> ids) {
    if (
      ids == null ||
      ids.isEmpty() ||
      ids.size() > 50 ||
      ids.stream().anyMatch(id -> id == null || id <= 0) ||
      new HashSet<>(ids).size() != ids.size()
    ) throw bad("请选择1至50条不同的消息");
    return ids;
  }

  /** 只隐藏本人的消息记录，批量操作在同一事务中完成；重复删除安全。 */
  @Transactional
  public void hideMessages(User user, long id, Selection request) {
    var conversation = conversation(user, id, true);
    for (long messageId : selectedMessages(request.messageIds())) {
      visibleMessage(user, conversation, messageId, true);
      db.update(
        "INSERT IGNORE INTO im_message_hidden(user_id,message_id) VALUES(?,?)",
        user.id,
        messageId
      );
    }
    changed(user.id);
  }

  /** 增量消息游标只会前进，独立同步删除编号确保同一用户的其他设备也能移除旧消息。 */
  public List<Long> hiddenMessages(User user, long id) {
    conversation(user, id, false);
    return db.queryForList(
      "SELECT h.message_id FROM im_message_hidden h JOIN im_message msg ON msg.id=h.message_id WHERE h.user_id=? AND msg.conversation_id=?",
      Long.class,
      user.id,
      id
    );
  }

  /**
   * 撤回仅允许原发送者操作普通消息，时间以数据库的 UTC 时钟为准。
   * 与发送、转发及删除共用会话锁，避免并发操作读到不一致的消息状态。
   * 撤回不产生新消息序号，而是更新原消息并发送实时变更通知。
   */
  @Transactional
  public Map<String, Object> recall(User user, long id, long messageId) {
    var c = conversation(user, id, true);
    var original = visibleMessage(user, c, messageId, false);
    if (number(original, "sender_id") != user.id) throw missing();
    if ("CALL".equals(original.get("kind"))) throw bad("通话记录不支持撤回");
    // 已撤回的请求可安全重试，也不会延长或重新开启撤回时限。
    if (original.get("recalled_at") != null) return messageView(user, original, isGroup(c));
    int updated = db.update(
      "UPDATE im_message SET recalled_at=UTC_TIMESTAMP(6) WHERE id=? AND recalled_at IS NULL " +
        "AND created_at>=UTC_TIMESTAMP(6)-INTERVAL 120 SECOND",
      messageId
    );
    if (updated != 1) throw conflict("消息发送已超过2分钟，无法撤回");
    changed(participants(id));
    return messageView(user, row("SELECT * FROM im_message WHERE id=?", messageId), isGroup(c));
  }

  /**
   * 重新编辑时才读取撤回文字，普通消息、引用及实时同步接口仍只返回撤回状态。
   * 必须是原发送者本人、原消息已撤回且仍属于本人可见的会话历史。
   * 返回内容仅用于填充输入框，修改后的文字由普通发送接口生成一条独立的新消息。
   */
  @Transactional(readOnly = true)
  public Map<String, Object> recalledText(User user, long id, long messageId) {
    var c = conversation(user, id, false);
    var original = visibleMessage(user, c, messageId, false);
    if (
      number(original, "sender_id") != user.id ||
      original.get("recalled_at") == null ||
      !"TEXT".equals(original.get("kind"))
    ) throw missing();
    var result = new LinkedHashMap<String, Object>();
    result.put("text", original.get("body").toString());
    var mentions = messageMentions(messageId);
    if (!mentions.isEmpty()) result.put("mentions", mentions);
    return result;
  }

  /** 独立于增量消息游标返回旧消息的状态变更，支持离线重连及其他设备实时更新。 */
  public Map<String, List<Long>> messageChanges(User user, long id) {
    var c = conversation(user, id, false);
    var recalled = db.queryForList(
      "SELECT id FROM im_message WHERE conversation_id=? AND seq>? AND recalled_at IS NOT NULL",
      Long.class,
      id,
      c.get("joined_seq")
    );
    return Map.of("hidden", hiddenMessages(user, id), "recalled", recalled);
  }

  /**
   * 按原会话序号逐条转发或合并成一张记录卡片。转发拥有目标会话独立编号，
   * 图片沿用受控存储文件；合并时复制姓名、日期和正文快照，公开资源保持动态可见性校验。
   */
  @Transactional
  public List<Map<String, Object>> forward(User user, long sourceId, Forward request) {
    long targetId = request.targetConversationId();
    List<Long> ids = selectedMessages(request.messageIds());
    if (
      request.clientKey() == null || !request.clientKey().matches("[A-Za-z0-9_-]{8,64}")
    ) throw bad("转发请求标识无效");
    // 按会话编号顺序加锁，避免两个用户同时在两场会话之间反向转发导致锁顺序冲突。
    var first = conversation(user, Math.min(sourceId, targetId), true);
    var second =
      sourceId == targetId ? first : conversation(user, Math.max(sourceId, targetId), true);
    var source = sourceId <= targetId ? first : second;
    var originals = new ArrayList<Map<String, Object>>();
    for (long messageId : ids) {
      var original = visibleMessage(user, source, messageId, false);
      if (original.get("recalled_at") != null) throw conflict("消息已撤回，无法转发");
      if ("CALL".equals(original.get("kind"))) throw bad("通话记录不支持转发");
      originals.add(original);
    }
    originals.sort(Comparator.comparingLong(message -> number(message, "seq")));
    if (Boolean.TRUE.equals(request.merge())) {
      if (originals.size() < 2) throw bad("合并转发请选择至少两条消息");
      var snapshots = new ArrayList<Map<String, Object>>();
      for (var original : originals) {
        snapshots.addAll(mergedSnapshot(original));
        if (snapshots.size() > 50) throw bad("合并后的聊天记录最多50条，请减少选择");
      }
      String fingerprint = AuthService.hash(
        "merge:" +
          originals
            .stream()
            .map(item -> item.get("id").toString())
            .toList()
      );
      return List.of(
        store(
          user,
          targetId,
          request.clientKey() + "-merged",
          "MERGED",
          "聊天记录",
          fingerprint,
          null,
          true,
          snapshots
        )
      );
    }
    var result = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < originals.size(); i++) {
      var original = originals.get(i);
      String kind = original.get("kind").toString();
      String body = original.get("body").toString();
      result.add(
        store(
          user,
          targetId,
          request.clientKey() + "-" + i,
          kind,
          body,
          AuthService.hash("forward:" + original.get("id")),
          null,
          true,
          kind.equals("MERGED") ? mergedSnapshot(original) : List.of()
        )
      );
    }
    return result;
  }

  /**
   * 二次合并已有聊天记录时展开其条目，避免卡片层层嵌套。普通消息则生成独立快照，
   * 原始附件保留存储键，目标消息的访问接口重新授权。
   */
  private List<Map<String, Object>> mergedSnapshot(Map<String, Object> original) {
    if ("MERGED".equals(original.get("kind"))) {
      return db.queryForList(
        "SELECT sender_id,sender_name,sent_at,kind,body FROM im_merged_item WHERE message_id=? ORDER BY item_position",
        original.get("id")
      );
    }
    return List.of(
      Map.of(
        "sender_id",
        original.get("sender_id"),
        "sender_name",
        person(member(number(original, "sender_id"))).get("name"),
        "sent_at",
        original.get("created_at"),
        "kind",
        original.get("kind"),
        "body",
        original.get("body")
      )
    );
  }

  /** 已读游标单调递增，多终端的较早回调无法把新消息重新标成未读。 */
  @Transactional
  public void read(User user, long id, Read input) {
    var c = conversation(user, id, true);
    if (input.seq() < 0 || input.seq() > number(c, "last_seq")) throw bad("已读序号无效");
    if (input.seq() > number(c, "read_seq")) {
      db.update(
        "UPDATE im_conversation_member SET read_seq=? WHERE conversation_id=? AND user_id=?",
        input.seq(),
        id,
        user.id
      );
      // 群聊不逐人展示已读回执，更新本人所有终端即可；私聊仍通知对方。
      if (isGroup(c)) changed(user.id);
      else changed(user.id, peer(user, c));
    }
  }

  /** 置顶、免打扰属于个人设置，仅通知本人其他终端刷新。 */
  @Transactional
  public void preferences(User user, long id, Preferences input) {
    conversation(user, id, true);
    db.update(
      "UPDATE im_conversation_member SET pinned=COALESCE(?,pinned),muted=COALESCE(?,muted) WHERE conversation_id=? AND user_id=?",
      input.pinned(),
      input.muted(),
      id,
      user.id
    );
    changed(user.id);
  }

  /** 在解码图片之前先检查会话成员身份，最终写入仍会在事务内重新验证。 */
  public void assertParticipant(User user, long conversationId) {
    conversation(user, conversationId, false);
  }

  @Transactional
  public void recordingPart(User user, long id, UUID upload, int part, byte[] bytes, String format) {
    if (part < 0 || part >= 256 || bytes.length == 0 || bytes.length > 2097152)
      throw bad("录制分片大小或序号无效");
    row("SELECT m.user_id FROM im_conversation_member m JOIN im_conversation c ON c.id=m.conversation_id WHERE c.namespace=? AND m.conversation_id=? AND m.user_id=? FOR UPDATE",
      namespace, id, user.id);
    String key = upload.toString();
    db.update("DELETE FROM im_recording_part WHERE owner_id=? AND message_id IS NULL AND created_at < NOW() - INTERVAL 1 DAY", user.id);
    db.update("INSERT INTO im_recording_part(owner_id,conversation_id,upload_id,part_no,content) VALUES(?,?,?,?,?)",
      user.id, id, key, part, bytes);
    if (format.isEmpty()) return;
    if (!Set.of("webm","mp4","m4a").contains(format)) throw bad("录制格式无效");
    var count = db.queryForObject("SELECT COUNT(*) FROM im_recording_part WHERE owner_id=? AND conversation_id=? AND upload_id=? AND message_id IS NULL",
      Integer.class, user.id, id, key);
    if (count == null || count != part + 1) throw bad("录制分片不完整");
    var result = send(user, id, new Send(key, "TEXT", "通话录制-" + key + "." + format, null, List.of()));
    db.update("UPDATE im_recording_part SET message_id=? WHERE owner_id=? AND conversation_id=? AND upload_id=? AND message_id IS NULL",
      result.get("id"), user.id, id, key);
  }

  public void downloadRecording(User user, long message, java.io.OutputStream out) {
    // 逐片读取，避免 JDBC 驱动将整段录像缓存在 JVM 堆中。
    String sql = """
      SELECT p.content FROM im_recording_part p
      JOIN im_message msg ON msg.id=p.message_id
      JOIN im_conversation c ON c.id=msg.conversation_id
      JOIN im_conversation_member m ON m.conversation_id=c.id
      WHERE c.namespace=? AND msg.id=? AND msg.recalled_at IS NULL
      AND m.user_id=? AND msg.seq>m.joined_seq AND p.part_no=?
      AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=m.user_id)
      """;
    for (int part = 0; part < 256; part++) {
      var data = db.queryForList(sql, byte[].class, namespace, message, user.id, part);
      if (data.isEmpty()) {
        if (part == 0) throw bad("录制文件不可用");
        break;
      }
      try { out.write(data.get(0)); }
      catch (java.io.IOException e) { throw new java.io.UncheckedIOException(e); }
    }
  }

  public String imageFile(User user, long message) {
    var image = row(
      "SELECT msg.body FROM im_message msg JOIN im_conversation c ON c.id=msg.conversation_id JOIN im_conversation_member m ON m.conversation_id=c.id WHERE c.namespace=? AND msg.id=? AND msg.kind='IMAGE' AND msg.recalled_at IS NULL AND m.user_id=? AND msg.seq>m.joined_seq AND NOT EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=m.user_id)",
      namespace,
      message,
      user.id
    );
    return image.get("body").toString();
  }

  /** 持久化通知仅包含接收者 ID，消息正文和资料权限始终由 SQL 查询接口控制。 */
  void changed(long... recipients) {
    for (long id : recipients)
      db.update("INSERT INTO im_outbox(namespace,user_id) VALUES(?,?)", namespace, id);
  }
}
