package com.researchhub.im;

import com.researchhub.auth.AuthService;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 结束语音通话后，将服务端计时的结果可靠追加到聊天记录。
 * 使用独立事务持久化，先锁会话再锁通话，与正常消息及群聊操作保持一致的锁顺序。
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class VoiceCallHistory {

  private final JdbcTemplate db;
  private final ImService im;
  private final String namespace;

  public VoiceCallHistory(
    JdbcTemplate db,
    ImService im,
    @Value("${app.redis-prefix}") String namespace
  ) {
    this.db = db;
    this.im = im;
    this.namespace = namespace;
  }

  /** 通话结束的状态已持久化，失败或进程重启后仍可重新处理，重复执行只写一次。 */
  @Scheduled(fixedDelay = 1000, initialDelay = 3000)
  @Transactional
  public void publish() {
    var pending = db.queryForList(
      "SELECT vc.id,vc.conversation_id FROM im_voice_call vc JOIN im_conversation c ON c.id=vc.conversation_id WHERE c.namespace=? AND vc.status='ENDED' AND vc.history_written=FALSE ORDER BY vc.conversation_id,vc.id LIMIT 100",
      namespace
    );
    for (var item : pending) {
      long callId = im.number(item, "id"),
        conversation = im.number(item, "conversation_id");
      var c = im.row(
        "SELECT id,last_seq FROM im_conversation WHERE id=? AND namespace=? FOR UPDATE",
        conversation,
        namespace
      );
      var call = im.row(
        "SELECT initiator_id,status,ended_at,history_written FROM im_voice_call WHERE id=? FOR UPDATE",
        callId
      );
      Object written = call.get("history_written");
      // 使用锁定读取得的最新标志，避免另一实例刚写入时读取到较早事务快照。
      if (
        !"ENDED".equals(call.get("status")) ||
        Boolean.TRUE.equals(written) ||
        (written instanceof Number n && n.intValue() != 0)
      ) continue;

      long seq = im.number(c, "last_seq") + 1;
      // 服务端专用键包含冒号，普通消息发送接口的客户端键规则无法伪造此记录。
      String key = "voice:call:" + callId;
      db.update(
        "INSERT INTO im_message(conversation_id,seq,sender_id,client_key,kind,body,request_hash,created_at) VALUES(?,?,?,?,'CALL',?,?,?)",
        conversation,
        seq,
        call.get("initiator_id"),
        key,
        String.valueOf(callId),
        AuthService.hash("CALL\n" + callId),
        call.get("ended_at")
      );
      db.update(
        "UPDATE im_conversation SET last_seq=?,updated_at=UTC_TIMESTAMP(6) WHERE id=?",
        seq,
        conversation
      );
      db.update("UPDATE im_voice_call SET history_written=TRUE WHERE id=?", callId);
      im.changed(im.participants(conversation));
    }
  }
}
