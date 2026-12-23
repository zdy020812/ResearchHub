package com.researchhub.im;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ibm.icu.text.Transliterator;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

/**
 * 会议纪要的授权、录制时间区间和持久化入口。
 * 录音与通话媒体分开处理，只有发起者控制全局录制状态；实际接听者可以授权本人麦克风参与纪要。
 */
@Service
public class MeetingMinutes {

  public record Control(String action, String clientId) {}

  public record Consent(String clientId, boolean allowed) {}

  private static final Transliterator SIMPLIFIED = Transliterator.getInstance(
    "Traditional-Simplified"
  );

  /**
   * 语音模型可能输出繁体文字。统一在纪要服务层做简繁规范化，
   * 历史记录、实时转写及复制下载共用此处理，发言人的账号昵称和时间戳仍按原值展示。
   */
  static synchronized String simplified(String text) {
    return text == null ? null : SIMPLIFIED.transliterate(text);
  }

  private final JdbcTemplate db;
  private final ImService im;
  private final ObjectMapper json;
  private final String namespace;

  public MeetingMinutes(
    JdbcTemplate db,
    ImService im,
    ObjectMapper json,
    @Value("${app.redis-prefix}") String namespace
  ) {
    this.db = db;
    this.im = im;
    this.json = json;
    this.namespace = namespace;
  }

  /** 复用会话成员权限及本次实际接听资格；未接听者不能读取纪要或上传声音。 */
  private Map<String, Object> call(User user, long id, boolean lock) {
    var initial = im.row(
      "SELECT vc.*,CAST(UNIX_TIMESTAMP(vc.created_at)*1000 AS UNSIGNED) AS started_ms " +
        "FROM im_voice_call vc JOIN im_conversation c ON c.id=vc.conversation_id WHERE vc.id=? AND c.namespace=?",
      id,
      namespace
    );
    var conversation = im.conversation(user, im.number(initial, "conversation_id"), lock);
    var member = im.row(
      "SELECT joined_at,state,client_id FROM im_voice_member WHERE call_id=? AND user_id=? AND joined_at IS NOT NULL",
      id,
      user.id
    );
    // 通话记录进入聊天历史后，也遵守个人删除及重新入群的历史可见边界。
    var history = db.queryForList(
      "SELECT msg.id,msg.seq,EXISTS(SELECT 1 FROM im_message_hidden h WHERE h.message_id=msg.id AND h.user_id=?) AS hidden " +
        "FROM im_message msg WHERE conversation_id=? AND client_key=?",
      user.id,
      conversation.get("id"),
      "voice:call:" + id
    );
    if (
      !history.isEmpty() &&
      (im.number(history.get(0), "seq") <= im.number(conversation, "joined_seq") ||
        truth(history.get(0).get("hidden")))
    ) throw im.missing();
    return lock
      ? im.row(
          "SELECT *,CAST(UNIX_TIMESTAMP(created_at)*1000 AS UNSIGNED) AS started_ms FROM im_voice_call WHERE id=? FOR UPDATE",
          id
        )
      : initial;
  }

  private static boolean truth(Object value) {
    return Boolean.TRUE.equals(value) || (value instanceof Number n && n.intValue() != 0);
  }

  private Map<String, Object> session(long id) {
    return db
      .queryForList("SELECT * FROM im_meeting_minutes WHERE call_id=?", id)
      .stream()
      .findFirst()
      .orElse(null);
  }

  private void joined(long id, long user, String clientId) {
    if (clientId == null || !clientId.matches("[A-Za-z0-9_-]{8,80}")) throw im.bad(
      "通话设备编号无效"
    );
    im.row(
      "SELECT user_id FROM im_voice_member WHERE call_id=? AND user_id=? AND state='JOINED' AND client_id=?",
      id,
      user,
      clientId
    );
  }

  private void owner(User user, Map<String, Object> call) {
    if (im.number(call, "initiator_id") != user.id) throw new ApiException(
      403,
      "MEETING_HOST_REQUIRED",
      "只有通话发起者可以控制会议纪要"
    );
  }

  private void notifyMembers(long id) {
    long[] recipients = db
      .queryForList(
        "SELECT user_id FROM im_voice_member WHERE call_id=? AND joined_at IS NOT NULL",
        Long.class,
        id
      )
      .stream()
      .mapToLong(Long::longValue)
      .toArray();
    im.changed(recipients);
  }

  private void grant(long id, long user, String clientId, boolean allow) {
    db.update(
      "INSERT INTO im_meeting_consent(call_id,user_id,client_id,allowed,consented_ms) VALUES(?,?,?,?,?) " +
        "ON DUPLICATE KEY UPDATE consented_ms=IF(allowed=VALUES(allowed),consented_ms,VALUES(consented_ms)),allowed=VALUES(allowed),ended_ms=NULL",
      id,
      user,
      clientId,
      allow,
      System.currentTimeMillis()
    );
  }

  /** 通话同步只携带轻量控制状态，长时间会议的逐句文字在纪要详情中按需读取。 */
  public Map<String, Object> status(long id, long user) {
    var minutes = session(id);
    if (minutes == null) return null;
    var result = new LinkedHashMap<String, Object>();
    result.put("state", minutes.get("state"));
    result.put("segmentId", minutes.get("active_segment_id"));
    result.put("serverNow", System.currentTimeMillis());
    var segments = db.queryForList(
      "SELECT started_ms FROM im_meeting_segment WHERE id=?",
      minutes.get("active_segment_id")
    );
    result.put("segmentStartedMs", segments.isEmpty() ? null : segments.get(0).get("started_ms"));
    result.put(
      "myConsent",
      db.queryForObject(
        "SELECT COUNT(*) FROM im_meeting_consent a JOIN im_voice_member m ON m.call_id=a.call_id AND m.user_id=a.user_id AND m.client_id=a.client_id " +
          "WHERE a.call_id=? AND a.user_id=? AND a.allowed=TRUE",
        Long.class,
        id,
        user
      ) > 0
    );
    return result;
  }

  /** 主持人开始、暂停及继续都在同一通话事务内处理，重复点击不会创建重复区间。 */
  @Transactional
  public Map<String, Object> control(User user, long id, Control input) {
    var call = call(user, id, true);
    owner(user, call);
    if (!"OPEN".equals(call.get("status"))) throw im.conflict("通话已经结束");
    joined(id, user.id, input.clientId());
    String action = Objects.toString(input.action(), "");
    var minutes = session(id);
    if ("PAUSE".equals(action)) {
      if (minutes == null) throw im.conflict("尚未开始会议纪要");
      pause(id);
    } else if ("START".equals(action) || "RESUME".equals(action)) {
      if (minutes == null) db.update(
        "INSERT INTO im_meeting_minutes(call_id,state) VALUES(?,'PAUSED')",
        id
      );
      else if (!Set.of("PAUSED", "RECORDING").contains(minutes.get("state"))) throw im.conflict(
        "当前纪要已进入总结流程"
      );
      grant(id, user.id, input.clientId(), true);
      if (minutes == null || !"RECORDING".equals(minutes.get("state"))) {
        db.update(
          "INSERT INTO im_meeting_segment(call_id,started_ms) VALUES(?,?)",
          id,
          System.currentTimeMillis()
        );
        Long segment = db.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
        db.update(
          "UPDATE im_meeting_minutes SET state='RECORDING',active_segment_id=? WHERE call_id=?",
          segment,
          id
        );
      }
    } else throw im.bad("无效的会议纪要操作");
    notifyMembers(id);
    return status(id, user.id);
  }

  /** 参会者可授权或取消授权自己的声音，不能改变其他成员或主持人的录制控制。 */
  @Transactional
  public Map<String, Object> consent(User user, long id, Consent input) {
    var call = call(user, id, true);
    if (!"OPEN".equals(call.get("status")) || session(id) == null) throw im.conflict(
      "当前没有进行中的会议纪要"
    );
    joined(id, user.id, input.clientId());
    grant(id, user.id, input.clientId(), input.allowed());
    notifyMembers(id);
    return status(id, user.id);
  }

  /** 主持人离开群通话时自动暂停，重新加入仍可继续；结束时由 finish 自动结算。 */
  void hostLeft(long id, long userId) {
    db.update(
      "UPDATE im_meeting_consent SET ended_ms=? WHERE call_id=? AND user_id=? AND ended_ms IS NULL",
      System.currentTimeMillis(),
      id,
      userId
    );
    var rows = db.queryForList("SELECT initiator_id FROM im_voice_call WHERE id=?", id);
    if (!rows.isEmpty() && im.number(rows.get(0), "initiator_id") == userId) pause(id);
  }

  private void pause(long id) {
    long now = System.currentTimeMillis();
    db.update(
      "UPDATE im_meeting_segment SET ended_ms=GREATEST(started_ms,?) WHERE call_id=? AND ended_ms IS NULL",
      now,
      id
    );
    db.update(
      "UPDATE im_meeting_minutes SET state='PAUSED',active_segment_id=NULL WHERE call_id=? AND state='RECORDING'",
      id
    );
  }

  /** 最终若干秒保留收尾窗口，让其他接听设备补交挂断前已经录制的最后一小段。 */
  void finish(long id) {
    pause(id);
    db.update(
      "UPDATE im_meeting_consent SET ended_ms=? WHERE call_id=? AND ended_ms IS NULL",
      System.currentTimeMillis(),
      id
    );
    db.update(
      "UPDATE im_meeting_minutes SET state='FINALIZING',active_segment_id=NULL,finalize_after=UTC_TIMESTAMP(6)+INTERVAL 12 SECOND " +
        "WHERE call_id=? AND state IN ('PAUSED','RECORDING')",
      id
    );
  }

  /**
   * 实际音频按独立片段上传，服务端核对授权设备、区间及时间范围。
   * 即使收到暂停通知稍晚，也只允许将合法录制区间内的声音送去语音识别。
   */
  @Transactional
  public Map<String, Object> audio(
    User user,
    long id,
    long segmentId,
    String clientId,
    String chunkKey,
    long startedMs,
    long endedMs,
    MultipartFile file
  ) {
    var call = call(user, id, true);
    var minutes = session(id);
    if (minutes == null) throw im.missing();
    if (
      !Set.of("RECORDING", "PAUSED", "FINALIZING").contains(minutes.get("state"))
    ) throw im.conflict("会议纪要正在总结或已经结束");
    if (
      "ENDED".equals(call.get("status")) &&
      !Boolean.TRUE.equals(
        db.queryForObject(
          "SELECT finalize_after>UTC_TIMESTAMP(6) FROM im_meeting_minutes WHERE call_id=?",
          Boolean.class,
          id
        )
      )
    ) throw im.conflict("录音补交时间已结束");
    var permission = im.row(
      "SELECT allowed,consented_ms,ended_ms FROM im_meeting_consent WHERE call_id=? AND user_id=? AND client_id=?",
      id,
      user.id,
      clientId
    );
    if (!truth(permission.get("allowed"))) throw im.conflict("本人未授权会议纪要");
    if (
      chunkKey == null ||
      !chunkKey.matches("[A-Za-z0-9_-]{8,80}") ||
      file.isEmpty() ||
      file.getSize() > 2 * 1024 * 1024 ||
      endedMs <= startedMs ||
      endedMs - startedMs > 35000 ||
      endedMs > System.currentTimeMillis() + 10000
    ) throw im.bad("会议录音片段无效");
    var segment = im.row(
      "SELECT * FROM im_meeting_segment WHERE id=? AND call_id=?",
      segmentId,
      id
    );
    long allowedStart = Math.max(
      im.number(segment, "started_ms"),
      im.number(permission, "consented_ms")
    );
    long allowedEnd =
      segment.get("ended_ms") == null ? System.currentTimeMillis() : im.number(segment, "ended_ms");
    if (permission.get("ended_ms") != null) allowedEnd = Math.min(
      allowedEnd,
      im.number(permission, "ended_ms")
    );
    long clippedStart = Math.max(startedMs, allowedStart);
    long clippedEnd = Math.min(endedMs, allowedEnd);
    if (clippedEnd - clippedStart < 100) return Map.of("accepted", false);
    byte[] bytes;
    try {
      bytes = file.getBytes();
    } catch (Exception e) {
      throw im.bad("录音读取失败");
    }
    db.update(
      "INSERT IGNORE INTO im_meeting_chunk(call_id,segment_id,user_id,speaker,client_id,chunk_key,started_ms,ended_ms,trim_start_ms,trim_end_ms,audio) " +
        "VALUES(?,?,?,?,?,?,?,?,?,?,?)",
      id,
      segmentId,
      user.id,
      im.person(im.member(user.id)).get("name"),
      clientId,
      chunkKey,
      clippedStart,
      clippedEnd,
      clippedStart - startedMs,
      clippedEnd - startedMs,
      bytes
    );
    return Map.of("accepted", true);
  }

  /** 详情只返回结构化时间线和总结；原始录音及内部模型配置不对浏览器开放。 */
  @Transactional(readOnly = true)
  public Map<String, Object> detail(User user, long id) {
    var call = call(user, id, false);
    var minutes = session(id);
    if (minutes == null) throw im.missing();
    var result = new LinkedHashMap<String, Object>();
    result.put("callId", id);
    result.put("state", minutes.get("state"));
    result.put("startedMs", call.get("started_ms"));
    result.put("summary", simplified((String) minutes.get("summary")));
    result.put("error", minutes.get("error_message"));
    result.put(
      "canRetry",
      im.number(call, "initiator_id") == user.id && "ENDED".equals(call.get("status"))
    );
    result.put(
      "segments",
      db.queryForList(
        "SELECT id,started_ms AS startedMs,ended_ms AS endedMs FROM im_meeting_segment WHERE call_id=? ORDER BY id",
        id
      )
    );
    result.put("transcript", transcript(id));
    var counts = db.queryForList(
      "SELECT state,COUNT(*) AS count FROM im_meeting_chunk WHERE call_id=? GROUP BY state",
      id
    );
    var progress = new LinkedHashMap<String, Object>();
    for (var count : counts) progress.put(count.get("state").toString(), count.get("count"));
    result.put("progress", progress);
    result.put(
      "participants",
      db.queryForList(
        "SELECT u.id,COALESCE(NULLIF(TRIM(u.nickname),''),CONCAT('成员 ',u.id)) AS name " +
          "FROM im_voice_member m JOIN app_user u ON u.id=m.user_id WHERE m.call_id=? AND m.joined_at IS NOT NULL ORDER BY u.id",
        id
      )
    );
    return result;
  }

  /** 将各设备识别的句子统一到会议时钟，重叠发言仍保留各自的发言人。 */
  List<Map<String, Object>> transcript(long id) {
    var lines = new ArrayList<Map<String, Object>>();
    for (var row : db.queryForList(
      "SELECT started_ms,ended_ms,speaker,user_id,transcript FROM im_meeting_chunk WHERE call_id=? AND state='DONE' ORDER BY started_ms,id",
      id
    )) {
      try {
        for (var item : json.readTree(row.get("transcript").toString())) {
          String text = simplified(item.path("text").asText("").strip());
          if (text.isEmpty()) continue;
          long start = im.number(row, "started_ms") + item.path("startMs").asLong();
          long end = Math.min(
            im.number(row, "ended_ms"),
            im.number(row, "started_ms") + item.path("endMs").asLong()
          );
          lines.add(
            Map.of(
              "speaker",
              row.get("speaker"),
              "userId",
              row.get("user_id"),
              "startMs",
              start,
              "endMs",
              Math.max(start, end),
              "text",
              text
            )
          );
        }
      } catch (Exception e) {
        throw new IllegalStateException("会议转写格式无效", e);
      }
    }
    lines.sort(Comparator.comparingLong(line -> im.number(line, "startMs")));
    return lines;
  }

  /** 厂商或语音识别暂时失败时，由发起者随时重试，不增加每日任务限额。 */
  @Transactional
  public Map<String, Object> retry(User user, long id) {
    var call = call(user, id, true);
    owner(user, call);
    var minutes = session(id);
    if (
      minutes == null ||
      !"ENDED".equals(call.get("status")) ||
      !Set.of("FAILED", "READY").contains(minutes.get("state"))
    ) throw im.conflict("当前纪要无法重试");
    db.update(
      "UPDATE im_meeting_chunk SET state='PENDING',attempts=0,next_attempt=UTC_TIMESTAMP(6),error_message=NULL WHERE call_id=? AND state='FAILED' AND audio IS NOT NULL",
      id
    );
    db.update(
      "UPDATE im_meeting_minutes SET state='FINALIZING',finalize_after=UTC_TIMESTAMP(6),error_message=NULL WHERE call_id=?",
      id
    );
    notifyMembers(id);
    return Map.of("ok", true);
  }

  void notifyReady(long id) {
    notifyMembers(id);
  }
}
