package com.researchhub.im;

import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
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

  public record Send(String clientKey, String kind, String body) {}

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

  private Map<String, Object> conversationView(User user, Map<String, Object> c) {
    long id = number(c, "id"),
      read = number(c, "read_seq");
    boolean group = isGroup(c);
    var result = new LinkedHashMap<String, Object>();
    result.put("id", id);
    result.put("type", group ? "GROUP" : "DIRECT");
    if (group) {
      result.put("group", groupInfo(id));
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
        "SELECT COUNT(*) FROM im_message WHERE conversation_id=? AND seq>? AND sender_id<>?",
        Long.class,
        id,
        Math.max(read, number(c, "joined_seq")),
        user.id
      )
    );
    result.put("pinned", c.get("pinned"));
    result.put("muted", c.get("muted"));
    result.put("updatedAt", c.get("updated_at"));
    var last = db.queryForList(
      "SELECT * FROM im_message WHERE conversation_id=? AND seq=? AND seq>?",
      id,
      c.get("last_seq"),
      c.get("joined_seq")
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

  /** 角标统计轻量查询；免打扰会话仍在消息列表显示未读，导航角标仅统计未静音会话。 */
  public Map<String, Object> badge(User user) {
    long unread = db.queryForObject(
      "SELECT COUNT(*) FROM im_message msg JOIN im_conversation_member m ON m.conversation_id=msg.conversation_id JOIN im_conversation c ON c.id=m.conversation_id WHERE c.namespace=? AND m.user_id=? AND m.muted=FALSE AND msg.seq>GREATEST(m.read_seq,m.joined_seq) AND msg.sender_id<>?",
      Long.class,
      namespace,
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
    return Map.of("unread", unread, "requests", requests);
  }

  /** 仅接受公开源的引用编号。每次显示卡片都查询当前可见性，撤回后只显示失效提示。 */
  private List<Map<String, Object>> publicSources(String kind, String query, Long id) {
    if (kind.equals("DOCUMENT")) {
      if (id != null) return db.queryForList(
        "SELECT id,title FROM document WHERE id=? AND visibility='PUBLIC' AND status='ACTIVE'",
        id
      );
      return db.queryForList(
        "SELECT id,title FROM document WHERE visibility='PUBLIC' AND status='ACTIVE' AND LOCATE(?,title)>0 ORDER BY id DESC LIMIT 30",
        query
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

  public List<Map<String, Object>> shareOptions(String kind, String query) {
    return publicSources(kind, text(query, 100), null);
  }

  private Map<String, Object> messageView(User user, Map<String, Object> message, boolean group) {
    var view = new LinkedHashMap<String, Object>();
    for (String field : List.of("id", "seq", "sender_id", "client_key", "kind", "created_at"))
      view.put(field, message.get(field));
    // 群聊中按真实发送者展示姓名与头像，保留原私聊的返回结构。
    if (group) view.put("sender", person(member(number(message, "sender_id"))));
    String kind = message.get("kind").toString(),
      body = message.get("body").toString();
    if (kind.equals("TEXT")) view.put("text", body);
    else if (kind.equals("IMAGE")) view.put("imageUrl", "/api/im/images/" + message.get("id"));
    else if (kind.equals("CALL")) view.put(
      "call",
      callSummary(user, message, Long.parseLong(body), group)
    );
    else {
      var source = publicSources(kind, "", Long.parseLong(body));
      view.put("share", source.isEmpty() ? null : source.get(0));
    }
    return view;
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
    String condition = term.isEmpty() ? "" : " AND kind='TEXT' AND LOCATE(?,body)>0";
    long bound = after != null ? after : before == null ? Long.MAX_VALUE : before;
    var args = new ArrayList<Object>(List.of(user.id, id, bound));
    if (!term.isEmpty()) args.add(term);
    args.add(size);
    var rows = db.queryForList(
      "SELECT msg.* FROM im_message msg JOIN im_conversation_member m ON m.conversation_id=msg.conversation_id AND m.user_id=? WHERE msg.conversation_id=? AND msg.seq>m.joined_seq AND msg.seq" +
        (after != null ? ">" : "<") +
        "?" +
        condition +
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
    return store(user, id, input.clientKey(), kind, body, AuthService.hash(kind + "\n" + body));
  }

  /** 上传服务使用图片内容摘要作为请求指纹，同一客户端键重传同一图片时复用原消息。 */
  @Transactional
  public Map<String, Object> sendImage(
    User user,
    long id,
    String key,
    String filename,
    String hash
  ) {
    return store(user, id, key, "IMAGE", filename, hash);
  }

  private Map<String, Object> store(
    User user,
    long id,
    String key,
    String kind,
    String body,
    String hash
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
      return messageView(user, existing, isGroup(c));
    }
    if (
      !isGroup(c) && (!"FRIENDS".equals(c.get("status")) || !enabled(member(peer(user, c))))
    ) throw conflict("当前好友关系无法发送消息");
    if (
      Set.of("DOCUMENT", "POST").contains(kind) &&
      publicSources(kind, "", Long.parseLong(body)).isEmpty()
    ) throw missing();
    // 锁住会话及好友关系，再分配下一个序号，确保并发发送有稳定的顺序。
    long seq = number(c, "last_seq") + 1;
    db.update(
      "INSERT INTO im_message(conversation_id,seq,sender_id,client_key,kind,body,request_hash) VALUES(?,?,?,?,?,?,?)",
      id,
      seq,
      user.id,
      key,
      kind,
      body,
      hash
    );
    db.update(
      "UPDATE im_conversation SET last_seq=?,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
      seq,
      id
    );
    // 发送动作不能标记对方此前发来的未读消息，已读游标由前端实际阅读后提交。
    changed(participants(id));
    return messageView(
      user,
      row("SELECT * FROM im_message WHERE conversation_id=? AND seq=?", id, seq),
      isGroup(c)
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

  public String imageFile(User user, long message) {
    var image = row(
      "SELECT msg.body FROM im_message msg JOIN im_conversation c ON c.id=msg.conversation_id JOIN im_conversation_member m ON m.conversation_id=c.id WHERE c.namespace=? AND msg.id=? AND msg.kind='IMAGE' AND m.user_id=? AND msg.seq>m.joined_seq",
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
