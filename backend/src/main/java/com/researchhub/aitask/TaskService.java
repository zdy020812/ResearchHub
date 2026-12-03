package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;

@Service
public class TaskService {
  private static final Logger log = LoggerFactory.getLogger(TaskService.class);
  private final TaskRepository repository;
  private final JdbcTemplate jdbc;
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final WorkerAccess workers;
  private final Clock clock;
  private final ZoneId zone;
  private final int defaultLimit;
  private final String prefix;
  private final DefaultRedisScript<List> admission = new DefaultRedisScript<>();
  private final DefaultRedisScript<Long> rollback = new DefaultRedisScript<>();

  public TaskService(
      TaskRepository repository,
      JdbcTemplate jdbc,
      StringRedisTemplate redis,
      ObjectMapper json,
      WorkerAccess workers,
      @Qualifier("aiTaskClock") Clock clock,
      @Value("${app.redis-prefix}") String prefix,
      @Value("${app.ai-daily-task-limit:20}") int limit,
      @Value("${app.ai-timezone:Asia/Shanghai}") String timezone) {
    this.repository = repository;
    this.jdbc = jdbc;
    this.redis = redis;
    this.json = json;
    this.workers = workers;
    this.clock = clock;
    this.prefix = prefix;
    this.zone = ZoneId.of(timezone);
    this.defaultLimit = limit;
    if (limit < 1 || limit > 1000)
      throw new IllegalArgumentException("Daily AI task limit must be 1..1000");
    admission.setLocation(new ClassPathResource("redis/admit_ai_task.lua"));
    admission.setResultType(List.class);
    rollback.setLocation(new ClassPathResource("redis/rollback_ai_admission.lua"));
    rollback.setResultType(Long.class);
  }

  public String quotaKey(long userId, LocalDate day) {
    return prefix + "ai:quota:" + userId + ":" + day;
  }

  public String idemKey(long userId, String key) {
    return prefix + "ai:idem:" + userId + ":" + AuthService.hash(key);
  }

  public String stream() {
    return prefix + "stream:ai:tasks";
  }

  LocalDate day() {
    return LocalDate.ofInstant(clock.instant(), zone);
  }

  private Input clean(Input body) {
    return new Input(
        body.title().trim(),
        body.prompt().trim(),
        body.scenario() == null ? "SUCCESS" : body.scenario(),
        body.durationSeconds() == null ? 8 : body.durationSeconds());
  }

  private String hash(Input input) {
    try {
      return AuthService.hash(json.writeValueAsString(input));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  @Transactional
  public Submitted submit(User owner, String key, Input body, String requestId) {
    workers.configured();
    if (key == null || !key.matches("[A-Za-z0-9_-]{8,80}"))
      throw new ApiException(400, "BAD_IDEMPOTENCY_KEY", "请提供 8～80 位的 Idempotency-Key");
    Input input = clean(body);
    String hash = hash(input), id = UUID.randomUUID().toString();
    LocalDate day = day();
    // 这是事务内的暂存行，并非 M3b 的持久化 CREATED 意图；只有准入与流水成功才提交。
    // 唯一键是长期幂等依据，Redis 的 24 小时幂等缓存过期后也不会重复创建。
    try {
      repository.insert(id, owner.id, key, hash, input, day);
    } catch (DuplicateKeyException duplicate) {
      Task previous = repository.intent(owner.id, key);
      if (!previous.requestHash().equals(hash))
        throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "相同提交标识已用于不同内容，请新建任务");
      return new Submitted(summary(previous), true);
    }
    int limit = repository.dayLimit(owner.id, day, defaultLimit, true),
        used = repository.used(owner.id, day);
    long ttl =
        Duration.between(clock.instant(), day.plusDays(8).atStartOfDay(zone).toInstant())
            .getSeconds();
    var keys = List.of(quotaKey(owner.id, day), idemKey(owner.id, key), stream());
    List<?> result =
        redis.execute(
            admission,
            keys,
            id,
            Integer.toString(limit),
            Integer.toString(used),
            Long.toString(ttl));
    String status = result == null ? "UNAVAILABLE" : String.valueOf(result.get(0));
    if (status.equals("LIMIT"))
      throw new ApiException(429, "DAILY_QUOTA_EXHAUSTED", "今日任务次数已用完，请明日再试");
    if (!status.equals("ACCEPTED"))
      throw new ApiException(503, "AI_ADMISSION_UNAVAILABLE", "任务准入状态暂不可用，请稍后重试或联系管理员");
    String message = String.valueOf(result.get(2));
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int completion) {
            if (completion != STATUS_COMMITTED)
              try {
                redis.execute(rollback, keys, id, message);
              } catch (Exception e) {
                log.warn("AI admission rollback needs reconciliation taskId={}", id);
              }
          }
        });
    repository.debit(id, owner.id, day);
    repository.audit(owner.id, "AI_TASK_SUBMIT", id, requestId);
    log.info("AI task admitted taskId={}", id);
    return new Submitted(summary(repository.find(id, false)), false);
  }

  public Quota quota(User owner) {
    LocalDate day = day();
    int limit = repository.dayLimit(owner.id, day, defaultLimit, false),
        used = repository.used(owner.id, day);
    String stored = redis.opsForValue().get(quotaKey(owner.id, day));
    boolean available = stored != null || used == 0;
    int remaining = stored == null ? (available ? limit : 0) : parseRemaining(stored, limit);
    return new Quota(
        day.toString(),
        zone.toString(),
        limit,
        available ? limit - remaining : used,
        remaining,
        day.plusDays(1).atStartOfDay(zone).toInstant().toString(),
        available,
        "受理即计次，失败或取消不退还；模拟执行不产生模型费用");
  }

  private int parseRemaining(String value, int limit) {
    try {
      int remaining = Integer.parseInt(value);
      if (remaining < 0 || remaining > limit) throw new NumberFormatException();
      return remaining;
    } catch (NumberFormatException e) {
      throw new ApiException(503, "AI_QUOTA_UNAVAILABLE", "任务额度状态异常，请联系管理员");
    }
  }

  public Map<String, Object> workerStatus() {
    return Map.of(
        "online",
        Boolean.TRUE.equals(redis.hasKey(prefix + "ai:worker:heartbeat")),
        "mode",
        "MOCK");
  }

  public String statusFilter(String status) {
    if (!status.isEmpty()
        && !List.of("QUEUED", "RUNNING", "CANCEL_REQUESTED", "SUCCEEDED", "FAILED", "CANCELLED")
            .contains(status)) throw new ApiException(400, "BAD_TASK_STATUS", "任务状态无效");
    return status;
  }

  public Page<Summary> list(User user, String status, int page, int size) {
    return repository.ownPage(user.id, statusFilter(status), page, size);
  }

  public Page<Operations> adminList(String status, int page, int size) {
    return repository.adminPage(statusFilter(status), page, size);
  }

  public Detail detail(User user, String id) {
    Task task = own(user, id, false);
    return new Detail(summary(task), task.prompt(), task.result(), true);
  }

  private Task own(User user, String id, boolean lock) {
    Task task = required(id, lock);
    if (task.userId() != user.id) throw missing();
    return task;
  }

  private Task required(String id, boolean lock) {
    Task task = repository.find(id, lock);
    if (task == null) throw missing();
    return task;
  }

  private ApiException missing() {
    return new ApiException(404, "TASK_NOT_FOUND", "任务不存在或无权访问");
  }

  @Transactional
  public Summary cancel(User user, String id, String requestId) {
    Task task = own(user, id, true);
    cancelTask(task, user.id, requestId);
    return summary(repository.find(id, false));
  }

  @Transactional
  public Operations adminCancel(User actor, String id, String requestId) {
    Task task = required(id, true);
    cancelTask(task, actor.id, requestId);
    return repository.operations(id);
  }

  private void cancelTask(Task task, long actor, String requestId) {
    if (terminal(task.status()) || task.status().equals("CANCEL_REQUESTED")) return;
    boolean queued = task.status().equals("QUEUED");
    String next = queued ? "CANCELLED" : "CANCEL_REQUESTED";
    jdbc.update(
        "UPDATE ai_task SET status=?,step=?,finished_at="
            + (queued ? "CURRENT_TIMESTAMP(6)" : "NULL")
            + " WHERE id=? AND status=?",
        next,
        next,
        task.id(),
        task.status());
    repository.audit(actor, "AI_TASK_CANCEL", task.id(), requestId);
  }

  private boolean ownerEnabled(Task task) {
    return jdbc.queryForObject(
            "SELECT status FROM app_user WHERE id=?", Integer.class, task.userId())
        == 1;
  }

  @Transactional
  public Claim claim(String id, ClaimBody body) {
    Task task = required(id, true);
    if (task.status().equals("QUEUED") && !ownerEnabled(task)) {
      jdbc.update(
          "UPDATE ai_task SET status='CANCELLED',step='CANCELLED',finished_at=CURRENT_TIMESTAMP(6)"
              + " WHERE id=? AND status='QUEUED'",
          id);
      return new Claim(false, id, "CANCELLED", task.runVersion(), null);
    }
    if (task.status().equals("CANCEL_REQUESTED") && body.workerId().equals(task.workerId())) {
      jdbc.update(
          "UPDATE ai_task SET status='CANCELLED',step='CANCELLED',finished_at=CURRENT_TIMESTAMP(6)"
              + " WHERE id=? AND status='CANCEL_REQUESTED'",
          id);
      return new Claim(false, id, "CANCELLED", task.runVersion(), null);
    }
    if (task.status().equals("QUEUED")) {
      jdbc.update(
          "UPDATE ai_task SET"
              + " status='RUNNING',step='PREPARING',worker_id=?,run_version=run_version+1,started_at=CURRENT_TIMESTAMP(6)"
              + " WHERE id=? AND status='QUEUED'",
          body.workerId(),
          id);
      task = repository.find(id, false);
      repository.audit(null, "AI_TASK_START", id, null);
    } else if (!task.status().equals("RUNNING") || !body.workerId().equals(task.workerId()))
      return new Claim(false, id, task.status(), task.runVersion(), null);
    return new Claim(
        true,
        id,
        "RUNNING",
        task.runVersion(),
        new Input(task.title(), task.prompt(), task.scenario(), task.durationSeconds()));
  }

  private void requireRun(Task task, String worker, long version) {
    if (task.runVersion() != version || !Objects.equals(task.workerId(), worker))
      throw new ApiException(409, "STALE_TASK_RUN", "任务执行版本已失效");
  }

  @Transactional
  public Callback progress(String id, ProgressBody body) {
    Task task = required(id, true);
    if (terminal(task.status())) return new Callback(task.status(), true);
    requireRun(task, body.workerId(), body.runVersion());
    if (!ownerEnabled(task) && task.status().equals("RUNNING")) {
      jdbc.update(
          "UPDATE ai_task SET status='CANCEL_REQUESTED',step='CANCEL_REQUESTED' WHERE id=? AND"
              + " status='RUNNING'",
          id);
      return new Callback("CANCEL_REQUESTED", true);
    }
    if (task.status().equals("CANCEL_REQUESTED")) return new Callback(task.status(), true);
    jdbc.update(
        "UPDATE ai_task SET progress=GREATEST(progress,?),step=? WHERE id=? AND status='RUNNING'"
            + " AND run_version=? AND worker_id=?",
        body.progress(),
        body.step(),
        id,
        body.runVersion(),
        body.workerId());
    return new Callback("RUNNING", false);
  }

  @Transactional
  public Callback finish(String id, FinishBody body) {
    Task task = required(id, true);
    if (terminal(task.status())) return new Callback(task.status(), true);
    requireRun(task, body.workerId(), body.runVersion());
    String status =
        task.status().equals("CANCEL_REQUESTED") || !ownerEnabled(task)
            ? "CANCELLED"
            : body.status();
    if (status.equals("SUCCEEDED") && (body.result() == null || body.result().isBlank()))
      throw new ApiException(400, "BAD_TASK_RESULT", "完成任务必须提供模拟结果");
    String result = status.equals("SUCCEEDED") ? body.result() : null,
        error = status.equals("FAILED") ? "MOCK_FAILURE" : null;
    // 终态 CAS 与运行版本同时校验，重复或迟到的 Worker 回调不能覆盖已取消/已完成结果。
    jdbc.update(
        "UPDATE ai_task SET"
            + " status=?,step=?,progress=?,result=?,error_code=?,finished_at=CURRENT_TIMESTAMP(6)"
            + " WHERE id=? AND status IN ('RUNNING','CANCEL_REQUESTED') AND run_version=? AND"
            + " worker_id=?",
        status,
        status,
        status.equals("SUCCEEDED") ? 100 : task.progress(),
        result,
        error,
        id,
        body.runVersion(),
        body.workerId());
    repository.audit(null, "AI_TASK_" + status, id, null);
    log.info("AI task finished taskId={} status={}", id, status);
    return new Callback(status, status.equals("CANCELLED"));
  }
}
