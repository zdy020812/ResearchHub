package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;

import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 数据库到 Redis Stream 的可靠发布桥梁。业务先在 SQL 事务中记录待发工作，后台再发布到 Stream 并更新状态。将“业务提交”和“消息发送”拆开，使发布中断能补偿重试。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class TaskOutbox {

  private static final Logger log = LoggerFactory.getLogger(TaskOutbox.class);
  private final TaskRuntime runtime;
  private final TaskRepository repo;
  private final StringRedisTemplate redis;
  private final JdbcTemplate jdbc;
  private final DefaultRedisScript<String> publishTask = TaskRuntime.script(
    "publish_ai_task",
    String.class
  );
  private final DefaultRedisScript<Long> publishEvent = TaskRuntime.script(
    "publish_ai_event",
    Long.class
  );

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskOutbox(
    TaskRuntime runtime,
    TaskRepository repo,
    StringRedisTemplate redis,
    JdbcTemplate jdbc
  ) {
    this.runtime = runtime;
    this.repo = repo;
    this.redis = redis;
    this.jdbc = jdbc;
  }

  /**
   * 扫描待发送 Outbox，把已提交工作投递到 Redis，失败留待后续补偿。
   */
  public void publish() {
    List<String> ids = jdbc.query(
      "SELECT id FROM ai_outbox WHERE namespace=? AND status='PENDING' AND next_retry_at<=? ORDER BY created_at,id LIMIT 100",
      (r, n) -> r.getString(1),
      repo.namespace(),
      repo.ts(repo.now())
    );
    for (String id : ids)
      try {
        runtime.locked(() -> {
          publishOne(id);
          return null;
        });
      } catch (Exception error) {
        runtime.transaction(() -> {
          jdbc.update(
            "UPDATE ai_outbox SET tries=tries+1,last_error='PUBLISH_FAILED',next_retry_at=? WHERE id=? AND status='PENDING'",
            repo.ts(repo.now().plusSeconds(2)),
            id
          );
          return null;
        });
        log.warn("AI outbox publish deferred eventId={}", id);
      }
  }

  /**
   * 将一项持久化待发工作投递到 Redis Stream。
   */
  public void publishOne(String id) {
    var rows = jdbc.queryForList(
      "SELECT * FROM ai_outbox WHERE id=? AND namespace=? AND status='PENDING' FOR UPDATE",
      id,
      repo.namespace()
    );
    if (rows.isEmpty()) return;
    var row = rows.get(0);
    String taskId = (String) row.get("task_id");
    Task task = repo.find(taskId, true);
    if (task == null) return;
    if ("TASK".equals(row.get("kind"))) {
      int attempt = ((Number) row.get("attempt")).intValue();
      long dispatch = ((Number) row.get("dispatch_version")).longValue();
      if (
        task.status().equals("QUEUED") &&
        task.attempt() == attempt &&
        task.dispatchVersion() == dispatch
      ) {
        String message = redis.execute(
          publishTask,
          List.of(runtime.stream(), repo.namespace() + "ai:outbox:" + id),
          taskId,
          Integer.toString(attempt),
          Long.toString(dispatch),
          id
        );
        if (message == null) throw runtime.unavailable();
        jdbc.update(
          "UPDATE ai_task SET last_message_id=?,last_dispatched_at=? WHERE id=?",
          message,
          repo.ts(repo.now()),
          taskId
        );
      }
    } else syncEvents(taskId, ((Number) row.get("event_seq")).longValue());
    // 与 XADD 无跨存储事务；重复事件靠 Redis 发布标识及业务 attempt/runVersion 去重。
    jdbc.update(
      "UPDATE ai_outbox SET status='SENT',published_at=?,last_error=NULL WHERE id=?",
      repo.ts(repo.now()),
      id
    );
  }

  /**
   * 按已保存事件序号补齐可推送的事件。
   */
  public void syncEvents(String id, long through) {
    var existing = redis.opsForStream().range(runtime.events(id), Range.unbounded());
    long last =
      existing == null || existing.isEmpty()
        ? 0
        : Long.parseLong(
            existing
              .get(existing.size() - 1)
              .getId()
              .getValue()
              .split("-")[0]
          );
    if (last >= through) return;
    var events =
      through - last > 256 ? repo.recentEvents(id, through) : repo.events(id, last, through);
    for (Event event : events) {
      Long result = redis.execute(
        publishEvent,
        List.of(runtime.events(id)),
        Long.toString(event.seq()),
        event.type(),
        event.payload()
      );
      if (result == null || result < 0) throw runtime.unavailable();
    }
  }

  /**
   * 检查并补偿持久化任务与消息投递之间的缺口。
   */
  public void repairMissingMessages() {
    runtime.locked(() -> {
      for (Task task : repo.matching("status='QUEUED' AND last_message_id IS NOT NULL")) {
        var entries = redis
          .opsForStream()
          .range(runtime.stream(), Range.closed(task.lastMessageId(), task.lastMessageId()));
        if (entries != null && !entries.isEmpty()) continue;
        jdbc.update(
          "UPDATE ai_task SET dispatch_version=dispatch_version+1,last_message_id=NULL,updated_at=? WHERE id=?",
          repo.ts(repo.now()),
          task.id()
        );
        repo.enqueue(repo.find(task.id(), false));
        repo.event(task.id(), "status", Map.of("recovered", true));
      }
      return null;
    });
  }
}
