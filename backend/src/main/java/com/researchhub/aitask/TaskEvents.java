package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;

import com.researchhub.ai.AiWorkGateway;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import jakarta.annotation.PreDestroy;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 任务 SSE 实时推送。SseEmitter 保持 HTTP 响应开放，按事件序号读取更新并处理快照/恢复；连接期间持续检查会话和资料权限，关闭页面或失效会话需要清理连接资源。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class TaskEvents {

  private final AuthService auth;
  private final TaskRepository repo;
  private final TaskRuntime runtime;
  private final TaskOutbox outbox;
  private final StringRedisTemplate redis;
  private final AiWorkGateway work;
  private final Set<Subscription> connections = ConcurrentHashMap.newKeySet();
  private final ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(4, r -> {
    Thread t = new Thread(r, "ai-sse");
    t.setDaemon(true);
    return t;
  });

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskEvents(
    AuthService auth,
    TaskRepository repo,
    TaskRuntime runtime,
    TaskOutbox outbox,
    StringRedisTemplate redis,
    AiWorkGateway work
  ) {
    this.auth = auth;
    this.repo = repo;
    this.runtime = runtime;
    this.outbox = outbox;
    this.redis = redis;
    this.work = work;
    pool.setRemoveOnCancelPolicy(true);
  }

  /**
   * 建立任务事件长连接，处理事件游标、快照与权限持续检查。
   */
  public SseEmitter subscribe(User user, String sessionHash, String id, String after) {
    Task task = repo.find(id, false);
    if (task == null || task.userId() != user.id) throw new ApiException(
      404,
      "TASK_NOT_FOUND",
      "任务不存在或无权访问"
    );
    work.readable(task);
    Long cursor = null;
    if (after != null && !after.isBlank()) try {
      if (!after.matches("[0-9]{1,18}-0")) throw new IllegalArgumentException();
      cursor = Long.parseLong(after.split("-")[0]);
    } catch (Exception e) {
      throw new ApiException(400, "BAD_EVENT_CURSOR", "事件游标无效");
    }
    var subscription = new Subscription(user, sessionHash, id, cursor);
    synchronized (connections) {
      if (
        connections.size() >= 64 ||
        connections
          .stream()
          .filter(s -> s.user == user.id)
          .count() >= 4
      ) throw new ApiException(429, "SSE_LIMIT", "打开的任务实时连接过多，请关闭多余页面");
      connections.add(subscription);
    }
    subscription.emitter.onCompletion(subscription::stop);
    subscription.emitter.onTimeout(subscription::stop);
    subscription.emitter.onError(error -> subscription.stop());
    subscription.future = pool.scheduleWithFixedDelay(
      subscription::tick,
      0,
      400,
      TimeUnit.MILLISECONDS
    );
    if (subscription.closed.get()) subscription.future.cancel(false);
    return subscription.emitter;
  }

  private class Subscription {

    final long user, version;
    final String sessionHash, id;
    final SseEmitter emitter = new SseEmitter(60000L);
    final AtomicBoolean closed = new AtomicBoolean();
    volatile ScheduledFuture<?> future;
    long cursor, lastHeartbeat;
    boolean initial;

    Subscription(User actor, String hash, String id, Long cursor) {
      this.user = actor.id;
      this.version = actor.authVersion;
      this.sessionHash = hash;
      this.id = id;
      this.cursor = cursor == null ? 0 : cursor;
      initial = cursor == null;
    }

    void stop() {
      if (closed.compareAndSet(false, true)) {
        connections.remove(this);
        if (future != null) future.cancel(false);
      }
    }

    void end() {
      stop();
      emitter.complete();
    }

    void send(long seq, String type, String payload) throws Exception {
      if (closed.get()) return;
      emitter.send(
        SseEmitter.event()
          .id(seq + "-0")
          .name(type)
          .data(payload)
      );
      cursor = seq;
    }

    void snapshot(Task task, String type) throws Exception {
      var data = new LinkedHashMap<String, Object>();
      data.put("task", summary(task));
      data.put("result", task.result());
      data.put("output", task.output());
      data.put("reason", type.equals("reset") ? "HISTORY_GAP" : "CURRENT_STATE");
      send(task.eventSeq(), type, repo.encode(data));
    }

    List<MapRecord<String, Object, Object>> records() {
      var rows = redis.opsForStream().range(runtime.events(id), Range.unbounded());
      return rows == null ? List.of() : rows;
    }

    void tick() {
      if (closed.get()) return;
      try {
        if (!auth.streamAuthorized(sessionHash, user, version)) {
          end();
          return;
        }
        Task task = repo.find(id, false);
        if (task == null || task.userId() != user || !work.canRead(task)) {
          end();
          return;
        }
        if (initial || cursor > task.eventSeq() || task.eventSeq() == 0) {
          snapshot(task, initial ? "snapshot" : "reset");
          initial = false;
        } else if (cursor < task.eventSeq()) {
          var rows = records();
          if (
            rows.isEmpty() ||
            Long.parseLong(
              rows
                .get(rows.size() - 1)
                .getId()
                .getValue()
                .split("-")[0]
            ) < task.eventSeq()
          ) {
            runtime.locked(() -> {
              outbox.syncEvents(id, task.eventSeq());
              return null;
            });
            rows = records();
          }
          int sent = 0;
          for (var row : rows) {
            long seq = Long.parseLong(row.getId().getValue().split("-")[0]);
            if (seq <= cursor || seq > task.eventSeq()) continue;
            // 有限回放窗口被裁剪或中间事件丢失时，用持久化快照复位，不能默默丢 delta。
            if (seq != cursor + 1) {
              snapshot(task, "reset");
              break;
            }
            send(
              seq,
              String.valueOf(row.getValue().get("type")),
              String.valueOf(row.getValue().get("data"))
            );
            if (++sent >= 64) break;
          }
        }
        if (cursor >= task.eventSeq() && terminal(task.status())) {
          end();
          return;
        }
        if (System.currentTimeMillis() - lastHeartbeat > 10000) {
          emitter.send(SseEmitter.event().comment("heartbeat"));
          lastHeartbeat = System.currentTimeMillis();
        }
      } catch (Exception error) {
        stop();
        emitter.completeWithError(error);
      }
    }
  }

  /**
   * 释放长连接/线程调度等资源，避免连接关闭后仍持有后台工作。
   */
  @PreDestroy
  public void close() {
    for (var subscription : List.copyOf(connections)) subscription.end();
    pool.shutdownNow();
  }
}
