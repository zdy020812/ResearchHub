package com.researchhub.im;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.researchhub.ai.ModelService;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 独立的会议纪要后台处理器。音频识别及模型总结不借用资料索引或问答额度，
 * 通过数据库状态领取工作、重试、恢复中断任务，网络处理使用独立线程避免阻塞通话心跳。
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class MeetingMinutesWorker {

  private final JdbcTemplate db;
  private final MeetingMinutes minutes;
  private final ModelService models;
  private final ObjectMapper json;
  private final String namespace;
  private final String serviceUrl;
  private final String workerToken;
  // 转写与总结分别使用有界执行器。大模型总结耗时较长时，其他会议仍可及时识别声音。
  private final ExecutorService transcriptionExecutor = Executors.newFixedThreadPool(2, r -> {
    Thread thread = new Thread(r, "meeting-transcription-worker");
    thread.setDaemon(true);
    return thread;
  });
  private final ExecutorService summaryExecutor = Executors.newSingleThreadExecutor(r -> {
    Thread thread = new Thread(r, "meeting-summary-worker");
    thread.setDaemon(true);
    return thread;
  });
  private final Semaphore transcriptionSlots = new Semaphore(2);
  private final AtomicBoolean summarizing = new AtomicBoolean();
  private final HttpClient http = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(8))
    .followRedirects(HttpClient.Redirect.NEVER)
    .build();

  public MeetingMinutesWorker(
    JdbcTemplate db,
    MeetingMinutes minutes,
    ModelService models,
    ObjectMapper json,
    @Value("${app.redis-prefix}") String namespace,
    @Value("${app.ai-service-url}") String serviceUrl,
    @Value("${app.ai-worker-token}") String workerToken
  ) {
    this.db = db;
    this.minutes = minutes;
    this.models = models;
    this.json = json;
    this.namespace = namespace;
    this.serviceUrl = serviceUrl.replaceAll("/+$", "");
    this.workerToken = workerToken;
  }

  /** 调度快速领取两个转写席位，同时启动独立的总结流程，避免实时音频等待长总结。 */
  @Scheduled(fixedDelay = 1000, initialDelay = 1000)
  public void tick() {
    for (int i = 0; i < 2 && transcriptionSlots.tryAcquire(); i++) {
      transcriptionExecutor.execute(() -> {
        try {
          for (int j = 0; j < 8 && transcribeOne(); j++) {
            // 当前队列存在音频时连续处理，回合结束后释放席位供下一次调度。
          }
        } catch (Exception ignored) {
          // 未领取的任务留在数据库，下一轮继续；不输出音频、逐字稿或模型密钥。
        } finally {
          transcriptionSlots.release();
        }
      });
    }
    if (summarizing.compareAndSet(false, true)) {
      summaryExecutor.execute(() -> {
        try {
          summarizeOne();
        } catch (Exception ignored) {
          // 总结异常由持久化状态及独立恢复检查兜底。
        } finally {
          summarizing.set(false);
        }
      });
    }
  }

  @PreDestroy
  public void close() {
    transcriptionExecutor.shutdownNow();
    summaryExecutor.shutdownNow();
  }

  /** 进程中断留下的处理中状态可重新领取，超过最大自动重试次数等待人工恢复。 */
  @Scheduled(fixedDelay = 30000, initialDelay = 5000)
  public void recover() {
    db.update(
      "UPDATE im_meeting_chunk q JOIN im_voice_call v ON v.id=q.call_id JOIN im_conversation c ON c.id=v.conversation_id " +
        "SET q.state=IF(q.attempts>=3,'FAILED','PENDING'),q.next_attempt=UTC_TIMESTAMP(6),q.error_message='识别处理曾中断' " +
        "WHERE c.namespace=? AND q.state='PROCESSING' AND q.processing_at<UTC_TIMESTAMP(6)-INTERVAL 3 MINUTE",
      namespace
    );
    db.update(
      "UPDATE im_meeting_minutes m JOIN im_voice_call v ON v.id=m.call_id JOIN im_conversation c ON c.id=v.conversation_id " +
        "SET m.state='FINALIZING',m.finalize_after=UTC_TIMESTAMP(6) WHERE c.namespace=? AND m.state='SUMMARIZING' " +
        "AND m.processing_at<UTC_TIMESTAMP(6)-INTERVAL 20 MINUTE",
      namespace
    );
    // 即使旧进程崩溃在通话结算后，也能补充关闭录制区间并触发总结。
    db.update(
      "UPDATE im_meeting_segment s JOIN im_voice_call v ON v.id=s.call_id JOIN im_conversation c ON c.id=v.conversation_id " +
        "SET s.ended_ms=GREATEST(s.started_ms,CAST(UNIX_TIMESTAMP(v.ended_at)*1000 AS UNSIGNED)) " +
        "WHERE c.namespace=? AND v.status='ENDED' AND s.ended_ms IS NULL",
      namespace
    );
    db.update(
      "UPDATE im_meeting_minutes m JOIN im_voice_call v ON v.id=m.call_id JOIN im_conversation c ON c.id=v.conversation_id " +
        "SET m.state='FINALIZING',m.active_segment_id=NULL,m.finalize_after=UTC_TIMESTAMP(6)+INTERVAL 12 SECOND " +
        "WHERE c.namespace=? AND v.status='ENDED' AND m.state IN ('RECORDING','PAUSED')",
      namespace
    );
  }

  private Map<String, Object> service(
    String path,
    byte[] body,
    String mediaType,
    Duration timeout
  ) throws Exception {
    URI uri = URI.create(serviceUrl + path);
    // 内部识别服务仅允许回环地址，复用原有 Worker 凭据，不向外传输音频。
    if (
      !"http".equals(uri.getScheme()) ||
      !Set.of("127.0.0.1", "localhost", "::1").contains(uri.getHost())
    ) throw new IllegalStateException("AI 内部服务地址无效");
    var request = HttpRequest.newBuilder(uri)
      .timeout(timeout)
      .header("Content-Type", mediaType)
      .header("X-Worker-Token", workerToken)
      .POST(HttpRequest.BodyPublishers.ofByteArray(body))
      .build();
    var response = http.send(request, HttpResponse.BodyHandlers.ofString());
    if (response.statusCode() != 200) {
      String error = "AI 服务暂不可用";
      try {
        error = json.readTree(response.body()).path("message").asText(error);
      } catch (Exception ignored) {}
      throw new IllegalStateException(error);
    }
    return json.readValue(response.body(), new TypeReference<Map<String, Object>>() {});
  }

  private String error(Exception error) {
    // 仅内部服务返回的已清洗业务错误可供用户诊断，连接异常不暴露内部地址或请求正文。
    String value =
      error instanceof IllegalStateException ? error.getMessage() : "AI 服务连接失败，请稍后重试";
    return Objects.toString(value, "会议纪要处理失败").substring(
      0,
      Math.min(500, Objects.toString(value, "会议纪要处理失败").length())
    );
  }

  private boolean transcribeOne() {
    var pending = db.queryForList(
      "SELECT q.* FROM im_meeting_chunk q JOIN im_voice_call v ON v.id=q.call_id JOIN im_conversation c ON c.id=v.conversation_id " +
        "WHERE c.namespace=? AND q.state='PENDING' AND q.next_attempt<=UTC_TIMESTAMP(6) ORDER BY q.id LIMIT 1",
      namespace
    );
    if (pending.isEmpty()) return false;
    var chunk = pending.get(0);
    long id = ((Number) chunk.get("id")).longValue();
    int attempt = ((Number) chunk.get("attempts")).intValue() + 1;
    if (
      db.update(
        "UPDATE im_meeting_chunk SET state='PROCESSING',attempts=?,processing_at=UTC_TIMESTAMP(6) WHERE id=? AND state='PENDING' AND attempts=?",
        attempt,
        id,
        attempt - 1
      ) != 1
    ) return true;
    try {
      var response = service(
        "/meeting/transcribe?trimStartMs=" +
          chunk.get("trim_start_ms") +
          "&trimEndMs=" +
          chunk.get("trim_end_ms"),
        (byte[]) chunk.get("audio"),
        "application/octet-stream",
        Duration.ofSeconds(100)
      );
      JsonNode segments = json.valueToTree(response.get("segments"));
      if (!segments.isArray()) throw new IllegalStateException("语音识别返回格式无效");
      // 保存前规范化新转写，历史记录也会在读取时统一转换。
      for (JsonNode segment : segments) {
        if (
          !(segment instanceof ObjectNode item) || !item.path("text").isTextual()
        ) throw new IllegalStateException("语音识别返回格式无效");
        item.put("text", MeetingMinutes.simplified(item.path("text").asText()));
      }
      db.update(
        "UPDATE im_meeting_chunk SET state='DONE',transcript=?,audio=NULL,error_message=NULL WHERE id=? AND state='PROCESSING' AND attempts=?",
        json.writeValueAsString(segments),
        id,
        attempt
      );
    } catch (Exception e) {
      db.update(
        "UPDATE im_meeting_chunk SET state=?,error_message=?,next_attempt=UTC_TIMESTAMP(6)+INTERVAL 10 SECOND WHERE id=? AND state='PROCESSING' AND attempts=?",
        attempt >= 3 ? "FAILED" : "PENDING",
        error(e),
        id,
        attempt
      );
    }
    return true;
  }

  /** 所有已接收的片段处理完毕以后才归纳，失败片段会在纪要详情标出，避免把缺失当成无发言。 */
  private boolean summarizeOne() {
    var pending = db.queryForList(
      "SELECT m.call_id,CAST(UNIX_TIMESTAMP(v.created_at)*1000 AS UNSIGNED) AS start_ms " +
        "FROM im_meeting_minutes m JOIN im_voice_call v ON v.id=m.call_id JOIN im_conversation c ON c.id=v.conversation_id " +
        "WHERE c.namespace=? AND m.state='FINALIZING' AND m.finalize_after<=UTC_TIMESTAMP(6) AND NOT EXISTS(" +
        "SELECT 1 FROM im_meeting_chunk q WHERE q.call_id=m.call_id AND q.state IN ('PENDING','PROCESSING')) ORDER BY m.call_id LIMIT 1",
      namespace
    );
    if (pending.isEmpty()) return false;
    var item = pending.get(0);
    long id = ((Number) item.get("call_id")).longValue();
    if (
      db.update(
        "UPDATE im_meeting_minutes SET state='SUMMARIZING',processing_at=UTC_TIMESTAMP(6) WHERE call_id=? AND state='FINALIZING'",
        id
      ) != 1
    ) return true;
    try {
      var lines = minutes.transcript(id);
      long failures = db.queryForObject(
        "SELECT COUNT(*) FROM im_meeting_chunk WHERE call_id=? AND state='FAILED'",
        Long.class,
        id
      );
      String summary;
      if (lines.isEmpty()) {
        if (failures > 0) throw new IllegalStateException("录音片段识别失败，请重试会议纪要");
        summary = "本次录制区间未识别到有效发言。可在时间线核对记录区间。";
      } else {
        var config = models.active("CHAT", true);
        if (
          config == null || "LOCAL".equals(config.get("provider"))
        ) throw new IllegalStateException("请在系统配置中启用可用的对话大模型");
        var response = service(
          "/meeting/summarize",
          json.writeValueAsBytes(
            Map.of(
              "model",
              config,
              "transcript",
              lines,
              "startedMs",
              item.get("start_ms"),
              "failedChunks",
              failures
            )
          ),
          "application/json",
          Duration.ofMinutes(15)
        );
        summary = MeetingMinutes.simplified(Objects.toString(response.get("summary"), "").strip());
        if (summary.isEmpty()) throw new IllegalStateException("大模型没有返回会议总结");
      }
      db.update(
        "UPDATE im_meeting_minutes SET state='READY',summary=?,error_message=NULL WHERE call_id=? AND state='SUMMARIZING'",
        summary,
        id
      );
    } catch (Exception e) {
      db.update(
        "UPDATE im_meeting_minutes SET state='FAILED',error_message=? WHERE call_id=? AND state='SUMMARIZING'",
        error(e),
        id
      );
    }
    minutes.notifyReady(id);
    return true;
  }
}
