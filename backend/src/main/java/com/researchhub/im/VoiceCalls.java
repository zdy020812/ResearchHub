package com.researchhub.im;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.user.User;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 实时音视频通话的控制面。MySQL 记录通话、参与成员和临时 WebRTC 信令，
 * Redis/WebSocket 仅负责唤醒客户端同步。音频、摄像头画面和屏幕共享通过 WebRTC 加密媒体连接传输。
 */
@Service
public class VoiceCalls {

  public record Start(
    long conversationId,
    String clientId,
    List<Long> memberIds,
    String mode,
    Boolean cameraEnabled
  ) {}

  public record Client(String clientId, Boolean cameraEnabled) {}

  /** 当前接听设备的媒体开关，允许摄像头和共享屏幕同时开启。 */
  public record Media(String clientId, boolean cameraEnabled, boolean screenSharing) {}

  public record Invite(String clientId, List<Long> memberIds) {}

  public record Signal(
    String clientId,
    long toUser,
    String toClient,
    String kind,
    String payload
  ) {}

  private final JdbcTemplate db;
  private final ImService im;
  private final ObjectMapper json;
  private final MeetingMinutes minutes;
  private final String namespace;
  private final String stun;
  private final String turn;
  private final String turnUser;
  private final String turnCredential;

  public VoiceCalls(
    JdbcTemplate db,
    ImService im,
    ObjectMapper json,
    MeetingMinutes minutes,
    @Value("${app.redis-prefix}") String namespace,
    @Value("${app.im-stun-url:}") String stun,
    @Value("${app.im-turn-url:}") String turn,
    @Value("${app.im-turn-username:}") String turnUser,
    @Value("${app.im-turn-credential:}") String turnCredential
  ) {
    this.db = db;
    this.im = im;
    this.json = json;
    this.minutes = minutes;
    this.namespace = namespace;
    this.stun = stun;
    this.turn = turn;
    this.turnUser = turnUser;
    this.turnCredential = turnCredential;
  }

  /** ICE 配置由部署环境提供，浏览器用 STUN 发现地址，必要时用 TURN 中继媒体。 */
  public List<Map<String, String>> iceServers() {
    var servers = new ArrayList<Map<String, String>>();
    if (!stun.isBlank()) servers.add(Map.of("urls", stun));
    if (!turn.isBlank()) servers.add(
      Map.of("urls", turn, "username", turnUser, "credential", turnCredential)
    );
    return servers;
  }

  private String client(String value) {
    if (value == null || !value.matches("[A-Za-z0-9_-]{8,80}")) throw im.bad("通话客户端标识无效");
    return value;
  }

  /** 个人通话仍需有效好友关系、对方账号正常；群通话要求用户是当前群成员。 */
  private Map<String, Object> permitted(User user, long conversation, boolean lock) {
    var c = im.conversation(user, conversation, lock);
    if (!im.isGroup(c)) {
      long peer =
        im.number(c, "low_user") == user.id ? im.number(c, "high_user") : im.number(c, "low_user");
      if (!"FRIENDS".equals(c.get("status")) || !im.enabled(im.member(peer))) throw im.conflict(
        "当前好友关系无法发起通话"
      );
    }
    return c;
  }

  /** 管理操作与群成员变动使用相同会话行锁，再锁当前通话，避免成员被移除后继续提交新信令。 */
  private Map<String, Object> lock(User user, long id) {
    var row = im.row(
      "SELECT vc.* FROM im_voice_call vc JOIN im_conversation c ON c.id=vc.conversation_id WHERE c.namespace=? AND vc.id=?",
      namespace,
      id
    );
    permitted(user, im.number(row, "conversation_id"), true);
    // 已受邀名单是本次通话的访问权限，未被选择的群成员不能通过猜测通话编号加入。
    invited(id, user.id);
    return im.row("SELECT * FROM im_voice_call WHERE id=? FOR UPDATE", id);
  }

  /** 与实际群成员权限同时生效的本次通话参与名单。 */
  private void invited(long call, long user) {
    im.row("SELECT user_id FROM im_voice_member WHERE call_id=? AND user_id=?", call, user);
  }

  private void open(Map<String, Object> call) {
    if (!"OPEN".equals(call.get("status"))) throw im.conflict("通话已经结束");
  }

  private void enrolled(long call, long user, String client) {
    im.row(
      "SELECT user_id FROM im_voice_member WHERE call_id=? AND user_id=? AND state='JOINED' AND client_id=?",
      call,
      user,
      client
    );
  }

  /** 一次事务为加入者绑定浏览器实例；唯一有效成员键避免同一账号并发加入两个通话。 */
  private void joinMember(long call, User user, String device, boolean cameraEnabled) {
    var rows = db.queryForList(
      "SELECT * FROM im_voice_member WHERE call_id=? AND user_id=? FOR UPDATE",
      call,
      user.id
    );
    if (
      !rows.isEmpty() &&
      "JOINED".equals(rows.get(0).get("state")) &&
      !device.equals(rows.get(0).get("client_id"))
    ) {
      throw im.conflict("账号已在另一设备通话");
    }
    if (rows.isEmpty()) throw im.missing();
    try {
      db.update(
        "UPDATE im_voice_member SET state='JOINED',client_id=?,camera_enabled=?,screen_sharing=FALSE,heartbeat_at=UTC_TIMESTAMP(6),joined_at=COALESCE(joined_at,UTC_TIMESTAMP(6)) WHERE call_id=? AND user_id=?",
        device,
        cameraEnabled,
        call,
        user.id
      );
    } catch (DuplicateKeyException e) {
      throw im.conflict("您已在其他通话中，请先挂断");
    }
    if (cameraEnabled) db.update("UPDATE im_voice_call SET media_mode='VIDEO' WHERE id=?", call);
  }

  /** 通知只发送给本次通话的受邀者及发起者，未选择的群成员不会收到来电。 */
  private void notifyCall(long call) {
    long[] ids = db
      .queryForList("SELECT user_id FROM im_voice_member WHERE call_id=?", Long.class, call)
      .stream()
      .mapToLong(Long::longValue)
      .toArray();
    im.changed(ids);
  }

  /** 从当前启用的群成员校验前端的选择；个人通话仍自动邀请唯一的好友。 */
  private Set<Long> recipients(User user, Map<String, Object> conversation, List<Long> selected) {
    long id = im.number(conversation, "id");
    var eligible = new LinkedHashSet<>(
      db.queryForList(
        "SELECT m.user_id FROM im_conversation_member m JOIN app_user u ON u.id=m.user_id AND u.status=1 WHERE m.conversation_id=? AND m.user_id<>?",
        Long.class,
        id,
        user.id
      )
    );
    if (!im.isGroup(conversation)) {
      if (eligible.isEmpty()) throw im.conflict("当前好友不可通话");
      return eligible;
    }
    if (selected == null || selected.isEmpty()) throw im.bad("请选择至少一位群成员");
    var chosen = new LinkedHashSet<>(selected);
    if (!eligible.containsAll(chosen)) throw im.conflict(
      "所选成员已退出群聊或账号不可用，请重新选择"
    );
    return chosen;
  }

  /** 发起已有好友/群组会话的通话；若该会话已经有群通话则直接加入同一场。 */
  @Transactional
  public Map<String, Object> start(User user, Start request) {
    String device = client(request.clientId());
    String mode = request.mode() == null ? "AUDIO" : request.mode();
    if (!Set.of("AUDIO", "VIDEO").contains(mode)) throw im.bad("无效的通话模式");
    boolean cameraEnabled = Boolean.TRUE.equals(request.cameraEnabled());
    long conversation = request.conversationId();
    var c = permitted(user, conversation, true);
    var existing = db.queryForList(
      "SELECT * FROM im_voice_call WHERE conversation_id=? AND status='OPEN' FOR UPDATE",
      conversation
    );
    if (!existing.isEmpty()) {
      long id = im.number(existing.get(0), "id");
      if (
        db
          .queryForList(
            "SELECT user_id FROM im_voice_member WHERE call_id=? AND user_id=?",
            Long.class,
            id,
            user.id
          )
          .isEmpty()
      ) {
        throw im.conflict("本群已有一场通话，请等待该通话结束后再发起");
      }
      return joinLocked(user, existing.get(0), id, device, cameraEnabled);
    }
    Set<Long> chosen = recipients(user, c, request.memberIds());
    db.update(
      "INSERT INTO im_voice_call(conversation_id,initiator_id,ring_until,media_mode) VALUES(?,?,UTC_TIMESTAMP(6)+INTERVAL 45 SECOND,?)",
      conversation,
      user.id,
      mode
    );
    long id = Objects.requireNonNull(db.queryForObject("SELECT LAST_INSERT_ID()", Long.class));
    // 只写入经过校验的被选成员和本人。每位受邀者各有响铃期限。
    db.update(
      "INSERT INTO im_voice_member(call_id,user_id,state,invited_by,invited_until) VALUES(?,?,'INVITED',?,UTC_TIMESTAMP(6)+INTERVAL 45 SECOND)",
      id,
      user.id,
      user.id
    );
    for (long member : chosen)
      db.update(
        "INSERT INTO im_voice_member(call_id,user_id,state,invited_by,invited_until) VALUES(?,?,'INVITED',?,UTC_TIMESTAMP(6)+INTERVAL 45 SECOND)",
        id,
        member,
        user.id
      );
    joinMember(id, user, device, cameraEnabled);
    notifyCall(id);
    return view(user, id);
  }

  @Transactional
  public Map<String, Object> join(User user, long id, Client request) {
    return joinLocked(
      user,
      lock(user, id),
      id,
      client(request.clientId()),
      Boolean.TRUE.equals(request.cameraEnabled())
    );
  }

  private Map<String, Object> joinLocked(
    User user,
    Map<String, Object> call,
    long id,
    String device,
    boolean cameraEnabled
  ) {
    open(call);
    invited(id, user.id);
    assertBeforeTimeout(call, id);
    joinMember(id, user, device, cameraEnabled);
    if (joined(id) >= 2) db.update(
      "UPDATE im_voice_call SET connected_at=COALESCE(connected_at,UTC_TIMESTAMP(6)) WHERE id=?",
      id
    );
    notifyCall(id);
    return view(user, id);
  }

  /**
   * 已接听的群成员可继续邀请其他成员。每次邀请有独立的 45 秒响铃时间，
   * 已加入及仍在响铃的成员保持原状态，允许重新邀请已拒接或已经离开的成员。
   */
  @Transactional
  public Map<String, Object> invite(User user, long id, Invite request) {
    String device = client(request.clientId());
    var call = lock(user, id);
    open(call);
    assertBeforeTimeout(call, id);
    enrolled(id, user.id, device);
    long conversation = im.number(call, "conversation_id");
    var c = im.conversation(user, conversation, false);
    if (!im.isGroup(c)) throw im.bad("仅群通话支持邀请其他成员");
    Set<Long> chosen = recipients(user, c, request.memberIds());
    int changed = 0;
    for (long member : chosen) {
      // 新席位使用插入，已存在成员只更新可重新邀请的状态，保留首次接听时间。
      int inserted = db.update(
        "INSERT IGNORE INTO im_voice_member(call_id,user_id,state,invited_by,invited_until) VALUES(?,?,'INVITED',?,UTC_TIMESTAMP(6)+INTERVAL 45 SECOND)",
        id,
        member,
        user.id
      );
      if (inserted > 0) changed++;
      else changed += db.update(
        "UPDATE im_voice_member SET state='INVITED',client_id=NULL,camera_enabled=FALSE,screen_sharing=FALSE,heartbeat_at=NULL,invited_by=?,invited_until=UTC_TIMESTAMP(6)+INTERVAL 45 SECOND WHERE call_id=? AND user_id=? AND (state IN ('DECLINED','LEFT') OR (state='INVITED' AND COALESCE(invited_until,?)<=UTC_TIMESTAMP(6)))",
        user.id,
        id,
        member,
        call.get("ring_until")
      );
    }
    if (changed > 0) {
      // 第一位成员仍未接听时，给新邀请保留完整的响铃窗口。
      db.update(
        "UPDATE im_voice_call SET ring_until=GREATEST(ring_until,UTC_TIMESTAMP(6)+INTERVAL 45 SECOND) WHERE id=? AND connected_at IS NULL",
        id
      );
      notifyCall(id);
    }
    return view(user, id);
  }

  private void assertBeforeTimeout(Map<String, Object> call, long id) {
    if (
      call.get("connected_at") == null &&
      Boolean.TRUE.equals(
        db.queryForObject(
          "SELECT ring_until<=UTC_TIMESTAMP(6) FROM im_voice_call WHERE id=?",
          Boolean.class,
          id
        )
      )
    ) throw im.conflict("来电已超时");
  }

  private int joined(long id) {
    return Objects.requireNonNull(
      db.queryForObject(
        "SELECT COUNT(*) FROM im_voice_member WHERE call_id=? AND state='JOINED'",
        Integer.class,
        id
      )
    );
  }

  private void finish(long id) {
    db.update(
      "UPDATE im_voice_call SET status='ENDED',ended_at=UTC_TIMESTAMP(6) WHERE id=? AND status='OPEN'",
      id
    );
    db.update(
      "UPDATE im_voice_member SET state='LEFT',client_id=NULL,camera_enabled=FALSE,screen_sharing=FALSE WHERE call_id=? AND state IN ('INVITED','JOINED')",
      id
    );
    db.update("DELETE FROM im_voice_signal WHERE call_id=?", id);
    minutes.finish(id);
    notifyCall(id);
  }

  /** 私聊中的拒接/挂断结束双方通话；群通话中仅离开自己的成员席位。 */
  @Transactional
  public void leave(User user, long id, Client request) {
    String device = client(request.clientId());
    var call = lock(user, id);
    if (!"OPEN".equals(call.get("status"))) return;
    long conversation = im.number(call, "conversation_id");
    var records = db.queryForList(
      "SELECT * FROM im_voice_member WHERE call_id=? AND user_id=?",
      id,
      user.id
    );
    if (records.isEmpty()) return;
    var member = records.get(0);
    if ("JOINED".equals(member.get("state"))) {
      if (!device.equals(member.get("client_id"))) throw im.conflict("请在接听设备上挂断");
      db.update(
        "UPDATE im_voice_member SET state='LEFT',client_id=NULL,camera_enabled=FALSE,screen_sharing=FALSE WHERE call_id=? AND user_id=?",
        id,
        user.id
      );
    } else if ("INVITED".equals(member.get("state"))) {
      db.update(
        "UPDATE im_voice_member SET state='DECLINED' WHERE call_id=? AND user_id=?",
        id,
        user.id
      );
    } else return;
    db.update(
      "DELETE FROM im_voice_signal WHERE call_id=? AND (from_user=? OR to_user=?)",
      id,
      user.id,
      user.id
    );
    minutes.hostLeft(id, user.id);
    boolean group = im.isGroup(im.conversation(user, conversation, false));
    if (!group || joined(id) == 0) finish(id);
    else notifyCall(id);
  }

  /** 只允许实际接听的浏览器续期。关闭页面、断网或异常退出后由定时检查释放席位。 */
  @Transactional
  public void heartbeat(User user, long id, Client request) {
    String device = client(request.clientId());
    var call = lock(user, id);
    open(call);
    enrolled(id, user.id, device);
    db.update(
      "UPDATE im_voice_member SET heartbeat_at=UTC_TIMESTAMP(6) WHERE call_id=? AND user_id=? AND state='JOINED' AND client_id=?",
      id,
      user.id,
      device
    );
  }

  /**
   * 同步当前成员的媒体状态。通话模式和共享历史一旦启用便保留到通话结束，
   * 接收端据此展示画面，聊天记录也能准确反映通话类型。
   */
  @Transactional
  public Map<String, Object> media(User user, long id, Media request) {
    String device = client(request.clientId());
    var call = lock(user, id);
    open(call);
    enrolled(id, user.id, device);
    db.update(
      "UPDATE im_voice_member SET camera_enabled=?,screen_sharing=? WHERE call_id=? AND user_id=?",
      request.cameraEnabled(),
      request.screenSharing(),
      id,
      user.id
    );
    if (request.cameraEnabled()) db.update(
      "UPDATE im_voice_call SET media_mode='VIDEO' WHERE id=?",
      id
    );
    if (request.screenSharing()) db.update(
      "UPDATE im_voice_call SET screen_shared=TRUE WHERE id=?",
      id
    );
    notifyCall(id);
    return view(user, id);
  }

  /** 信令只允许实际加入同一通话的两个浏览器交换，内容有类型和大小限制。 */
  @Transactional
  public void signal(User user, long id, Signal request) {
    String sender = client(request.clientId()),
      target = client(request.toClient());
    var call = lock(user, id);
    open(call);
    enrolled(id, user.id, sender);
    if (request.toUser() == user.id) throw im.bad("请选择其他通话成员");
    long conversation = im.number(call, "conversation_id");
    im.row(
      "SELECT m.user_id FROM im_conversation_member m JOIN app_user u ON u.id=m.user_id AND u.status=1 WHERE m.conversation_id=? AND m.user_id=?",
      conversation,
      request.toUser()
    );
    enrolled(id, request.toUser(), target);
    if (
      request.kind() == null ||
      !Set.of("OFFER", "ANSWER", "ICE", "RECORD").contains(request.kind()) ||
      request.payload() == null ||
      request.payload().length() > 65536
    ) throw im.bad("无效的通话信令");
    try {
      var payload = json.readTree(request.payload());
      if (payload == null || !payload.isObject()) throw im.bad("无效的通话信令");
      if (
        !"ICE".equals(request.kind()) &&
        !"RECORD".equals(request.kind()) &&
        (!request.kind().equalsIgnoreCase(payload.path("type").asText()) ||
          !payload.path("sdp").isTextual())
      ) throw im.bad("无效的会话描述");
      if ("RECORD".equals(request.kind()) && (
        !Set.of("ask", "yes", "live", "stop").contains(payload.path("action").asText()) ||
        !Set.of("录音", "录像").contains(payload.path("mode").asText()) ||
        !payload.path("id").asText().matches("[a-f0-9-]{36}") || request.payload().length() > 256
      )) throw im.bad("无效的录制通知");
      if ("ICE".equals(request.kind()) && !payload.path("candidate").isTextual()) throw im.bad(
        "无效的 ICE 候选地址"
      );
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw im.bad("无效的通话信令");
    }
    db.update(
      "INSERT INTO im_voice_signal(call_id,from_user,from_client,to_user,to_client,kind,payload) VALUES(?,?,?,?,?,?,?)",
      id,
      user.id,
      sender,
      request.toUser(),
      target,
      request.kind(),
      request.payload()
    );
    im.changed(request.toUser());
  }

  /** 通话视图仅返回当前成员可见的通话信息及已接听的其他浏览器。 */
  private Map<String, Object> view(User user, long id) {
    var call = im.row("SELECT * FROM im_voice_call WHERE id=?", id);
    long conversation = im.number(call, "conversation_id");
    var c = permitted(user, conversation, false);
    boolean group = im.isGroup(c);
    var info = group
      ? im.groupInfo(conversation)
      : im.person(
          im.member(
            im.number(c, "low_user") == user.id
              ? im.number(c, "high_user")
              : im.number(c, "low_user")
          )
        );
    var mine = db.queryForList(
      "SELECT state,client_id,invited_by,invited_until FROM im_voice_member WHERE call_id=? AND user_id=?",
      id,
      user.id
    );
    if (mine.isEmpty()) throw im.missing();
    var participants = db
      .queryForList(
        "SELECT vm.user_id,vm.client_id,vm.camera_enabled,vm.screen_sharing,u.id,u.nickname,u.avatar,u.status FROM im_voice_member vm JOIN im_conversation_member m ON m.conversation_id=? AND m.user_id=vm.user_id JOIN app_user u ON u.id=vm.user_id AND u.status=1 WHERE vm.call_id=? AND vm.state='JOINED' ORDER BY vm.user_id",
        conversation,
        id
      )
      .stream()
      .map(r -> {
        var item = new LinkedHashMap<>(im.person(r));
        item.put("clientId", r.get("client_id"));
        item.put("cameraEnabled", r.get("camera_enabled"));
        item.put("screenSharing", r.get("screen_sharing"));
        return item;
      })
      .toList();
    var result = new LinkedHashMap<String, Object>();
    result.put("id", id);
    result.put("conversationId", conversation);
    result.put("group", group);
    result.put("name", info.get("name"));
    result.put("avatar", info.get("avatar"));
    result.put("initiator", im.person(im.member(im.number(call, "initiator_id"))));
    result.put("status", call.get("status"));
    result.put("mode", call.get("media_mode"));
    result.put("ringUntil", call.get("ring_until"));
    result.put(
      "myRingUntil",
      Objects.requireNonNullElse(mine.get(0).get("invited_until"), call.get("ring_until"))
    );
    result.put(
      "inviter",
      im.person(
        im.member(
          mine.get(0).get("invited_by") == null
            ? im.number(call, "initiator_id")
            : im.number(mine.get(0), "invited_by")
        )
      )
    );
    result.put("connectedAt", call.get("connected_at"));
    result.put("myState", mine.get(0).get("state"));
    result.put("myClient", mine.get(0).get("client_id"));
    result.put("participants", participants);
    result.put("minutes", minutes.status(id, user.id));
    result.put(
      "invitees",
      db
        .queryForList(
          "SELECT u.id,u.nickname,u.avatar,u.status,vm.state,vm.invited_until FROM im_voice_member vm JOIN im_conversation_member m ON m.conversation_id=? AND m.user_id=vm.user_id JOIN app_user u ON u.id=vm.user_id AND u.status=1 WHERE vm.call_id=? AND vm.state<>'JOINED' ORDER BY vm.user_id",
          conversation,
          id
        )
        .stream()
        .map(r -> {
          var item = new LinkedHashMap<>(im.person(r));
          item.put("state", r.get("state"));
          item.put(
            "ringUntil",
            Objects.requireNonNullElse(r.get("invited_until"), call.get("ring_until"))
          );
          return item;
        })
        .toList()
    );
    return result;
  }

  /** 统一同步所有进行中的来电、当前通话与当前浏览器的增量信令。送达游标只由客户端前进。 */
  public Map<String, Object> sync(User user, String device, long after) {
    client(device);
    var calls = db.queryForList(
      "SELECT vc.id FROM im_voice_call vc JOIN im_conversation c ON c.id=vc.conversation_id JOIN im_conversation_member m ON m.conversation_id=c.id AND m.user_id=? JOIN im_voice_member vm ON vm.call_id=vc.id AND vm.user_id=m.user_id LEFT JOIN im_friend f ON f.id=c.friend_id WHERE vc.status='OPEN' AND c.namespace=? AND (c.friend_id IS NULL OR f.status='FRIENDS') ORDER BY vc.id DESC",
      Long.class,
      user.id,
      namespace
    );
    var views = new ArrayList<Map<String, Object>>();
    for (long id : calls) {
      try {
        views.add(view(user, id));
      } catch (com.researchhub.common.ApiException ignored) {
        // 群成员可能刚被移除，旧快照不再返回给该用户。
      }
    }
    var signals = db.queryForList(
      "SELECT s.id,s.call_id,s.from_user,s.from_client,s.kind,s.payload FROM im_voice_signal s JOIN im_voice_call vc ON vc.id=s.call_id AND vc.status='OPEN' JOIN im_conversation c ON c.id=vc.conversation_id AND c.namespace=? JOIN im_voice_member vm ON vm.call_id=s.call_id AND vm.user_id=s.to_user AND vm.client_id=s.to_client AND vm.state='JOINED' JOIN im_voice_member sender ON sender.call_id=s.call_id AND sender.user_id=s.from_user AND sender.client_id=s.from_client AND sender.state='JOINED' JOIN app_user sender_user ON sender_user.id=s.from_user AND sender_user.status=1 JOIN im_conversation_member m ON m.conversation_id=c.id AND m.user_id=s.to_user JOIN im_conversation_member other ON other.conversation_id=c.id AND other.user_id=s.from_user LEFT JOIN im_friend f ON f.id=c.friend_id WHERE (c.friend_id IS NULL OR f.status='FRIENDS') AND s.to_user=? AND s.to_client=? AND s.id>? ORDER BY s.id LIMIT 100",
      namespace,
      user.id,
      device,
      Math.max(0, after)
    );
    return Map.of("calls", views, "signals", signals);
  }

  /** 检查断线、账号停用、退群及 45 秒无人接听，并释放失效席位。 */
  @Scheduled(fixedDelay = 5000, initialDelay = 5000)
  @Transactional
  public void sweep() {
    var calls = db.queryForList(
      "SELECT vc.* FROM im_voice_call vc WHERE vc.status='OPEN' AND vc.conversation_id IN (SELECT id FROM im_conversation WHERE namespace=?) ORDER BY vc.id FOR UPDATE SKIP LOCKED",
      namespace
    );
    for (var call : calls) {
      long id = im.number(call, "id"),
        conversation = im.number(call, "conversation_id");
      var expired = db.queryForList(
        "SELECT vm.user_id FROM im_voice_member vm LEFT JOIN im_conversation_member m ON m.conversation_id=? AND m.user_id=vm.user_id LEFT JOIN app_user u ON u.id=vm.user_id WHERE vm.call_id=? AND vm.state='JOINED' AND (m.user_id IS NULL OR u.status<>1 OR vm.heartbeat_at<UTC_TIMESTAMP(6)-INTERVAL 30 SECOND)",
        Long.class,
        conversation,
        id
      );
      for (long member : expired) {
        minutes.hostLeft(id, member);
        db.update(
          "UPDATE im_voice_member SET state='LEFT',client_id=NULL,camera_enabled=FALSE,screen_sharing=FALSE WHERE call_id=? AND user_id=?",
          id,
          member
        );
        db.update(
          "DELETE FROM im_voice_signal WHERE call_id=? AND (from_user=? OR to_user=?)",
          id,
          member,
          member
        );
      }
      int removed = expired.size();
      var conversationRow = im.row(
        "SELECT c.friend_id,f.status AS friend_status FROM im_conversation c LEFT JOIN im_friend f ON f.id=c.friend_id WHERE c.id=?",
        conversation
      );
      boolean direct = conversationRow.get("friend_id") != null;
      int joined = joined(id);
      boolean timedOut =
        call.get("connected_at") == null &&
        Boolean.TRUE.equals(
          db.queryForObject(
            "SELECT ring_until<=UTC_TIMESTAMP(6) FROM im_voice_call WHERE id=?",
            Boolean.class,
            id
          )
        );
      if (
        joined == 0 ||
        timedOut ||
        (direct &&
          (!"FRIENDS".equals(conversationRow.get("friend_status")) ||
            (call.get("connected_at") != null && joined < 2)))
      ) {
        finish(id);
      } else if (removed > 0) notifyCall(id);
    }
    // 信令从未作为聊天记录展示，连接建立后短期保留只为补拉。
    db.update(
      "DELETE s FROM im_voice_signal s JOIN im_voice_call vc ON vc.id=s.call_id JOIN im_conversation c ON c.id=vc.conversation_id WHERE c.namespace=? AND s.created_at<UTC_TIMESTAMP(6)-INTERVAL 5 MINUTE",
      namespace
    );
  }
}
