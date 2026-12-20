package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;

import com.researchhub.ai.AiWorkGateway;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.time.*;
import java.util.*;
import org.slf4j.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.*;

/**
 * 后台任务状态机。提交、配额确认、领取、续期回调、完成、取消与重试都汇集在这里。理解关键边界：SQL 保存任务事实，Redis 协调额度/并发；runVersion 和 leaseToken 用来拒绝旧执行者的迟到回调。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class TaskService {

  private static final Logger log = LoggerFactory.getLogger(TaskService.class);
  private final TaskRepository repo;
  private final TaskRuntime runtime;
  private final TaskSettings settings;
  private final JdbcTemplate jdbc;
  private final WorkerAccess workers;
  private final AiWorkGateway work;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskService(
    TaskRepository repo,
    TaskRuntime runtime,
    TaskSettings settings,
    JdbcTemplate jdbc,
    WorkerAccess workers,
    AiWorkGateway work
  ) {
    this.repo = repo;
    this.runtime = runtime;
    this.settings = settings;
    this.jdbc = jdbc;
    this.workers = workers;
    this.work = work;
  }

  /**
   * 构造按用户、日期及额度类型区分的 Redis 配额键。
   */
  public String quotaKey(long user, LocalDate day) {
    return runtime.quotaKey(user, day);
  }

  /**
   * 构造当前用户的一次操作请求键，同一意图重试复用它。
   */
  public String idemKey(long user, String key) {
    return runtime.idemKey(user, key);
  }

  /**
   * 取得当前命名空间的任务消息 Stream 键。
   */
  public String stream() {
    return runtime.stream();
  }

  /**
   * 规范化输入或清理历史数据，结合返回类型与调用位置理解。
   */
  private Input clean(Input input) {
    if (
      input.title() == null ||
      input.title().isBlank() ||
      input.title().length() > 120 ||
      input.prompt() == null ||
      input.prompt().isBlank() ||
      input.prompt().length() > 4000
    ) throw new ApiException(400, "BAD_TASK_INPUT", "任务标题或输入无效");
    String scenario = input.scenario() == null ? "SUCCESS" : input.scenario();
    int duration = input.durationSeconds() == null ? 8 : input.durationSeconds();
    if (
      !List.of("SUCCESS", "FAIL", "FAIL_ONCE", "RETRY_EXHAUSTION").contains(scenario) ||
      duration < 1 ||
      duration > 30
    ) throw new ApiException(400, "BAD_TASK_INPUT", "模拟场景或时长无效");
    return new Input(input.title().trim(), input.prompt().trim(), scenario, duration);
  }

  /**
   * 受理一次业务请求；最终执行或预约确认可能在后台完成。
   */
  public Submitted submit(User owner, String key, Input body, String requestId) {
    return submitWork(owner, key, body, requestId, "MOCK", Map.of());
  }

  /**
   * 保存任务意图，并进入配额确认与排队流程。
   */
  public Submitted submitWork(
    User owner,
    String key,
    Input body,
    String requestId,
    String type,
    Map<String, Object> payload
  ) {
    workers.configured();
    if (
      !Set.of(
        "MOCK",
        "INDEX_DOCUMENT",
        "RAG_ANSWER",
        "DOCUMENT_ANALYSIS",
        "RESEARCH_REPORT"
      ).contains(type)
    ) throw new IllegalArgumentException("Invalid task type");
    if (key == null || !key.matches("[A-Za-z0-9_-]{8,80}")) throw new ApiException(
      400,
      "BAD_IDEMPOTENCY_KEY",
      "请提供 8～80 位的 Idempotency-Key"
    );
    Input input = clean(body);
    String hash = type.equals("MOCK")
      ? AuthService.hash(repo.encode(input))
      : AuthService.hash(
          repo.encode(
            Map.of(
              "type",
              type,
              "input",
              input,
              "request",
              payload.getOrDefault("request", Map.of())
            )
          )
        );
    String proposed = UUID.randomUUID().toString();
    boolean created;
    try {
      // 意图使用独立事务先提交。即使后续 Redis/SQL 故障，扫描器仍能找到本次请求。
      runtime.transaction(() -> {
        repo.insert(proposed, owner.id, key, hash, input, runtime.day(), settings.maxAttempts);
        if (!type.equals("MOCK")) {
          jdbc.update(
            "UPDATE ai_task SET task_type=?,work_json=? WHERE id=?",
            type,
            repo.encode(payload),
            proposed
          );
          work.intent(repo.find(proposed, false));
        }
        return null;
      });
      created = true;
    } catch (DuplicateKeyException duplicate) {
      created = false;
    }
    Task intent = created ? required(proposed, false) : repo.intent(owner.id, key);
    if (!intent.requestHash().equals(hash)) throw new ApiException(
      409,
      "IDEMPOTENCY_CONFLICT",
      "相同提交标识已用于不同内容，请新建任务"
    );
    Task confirmed;
    try {
      confirmed = runtime.locked(() -> confirm(intent.id(), requestId));
    } catch (ApiException e) {
      throw e;
    } catch (Exception e) {
      log.warn(
        "AI intent awaits confirmation taskId={} reason={}",
        intent.id(),
        e.getClass().getSimpleName()
      );
      var unavailable = runtime.unavailable();
      unavailable.initCause(e);
      throw unavailable;
    }
    if (!confirmed.admitted()) {
      if ("DAILY_QUOTA_EXHAUSTED".equals(confirmed.errorCode())) throw new ApiException(
        429,
        "DAILY_QUOTA_EXHAUSTED",
        "今日任务次数已用完，请明日以新意图提交"
      );
      if (terminal(confirmed.status())) throw new ApiException(
        409,
        "INTENT_CLOSED",
        "该提交意图已关闭，请新建任务"
      );
      throw runtime.unavailable();
    }
    return new Submitted(summary(confirmed), !created);
  }

  /**
   * 在额度预留后确认任务排队，把扣减流水、Outbox 和事件持久化，避免重复计费。
   */
  private Task confirm(String id, String requestId) {
    Task task = required(id, true);
    if (!task.status().equals("CREATED")) return task;
    if (
      !ownerEnabled(task) ||
      !work.canRead(task) ||
      Instant.parse(task.createdAt()).plus(Duration.ofDays(1)).isBefore(repo.now())
    ) {
      jdbc.update(
        "UPDATE ai_task SET status='FAILED',step='ADMISSION_EXPIRED',error_code='ADMISSION_EXPIRED',finished_at=?,updated_at=? WHERE id=?",
        repo.ts(repo.now()),
        repo.ts(repo.now()),
        id
      );
      work.terminal(task, "FAILED", "ADMISSION_EXPIRED");
      repo.event(id, "status", Map.of());
      return required(id, false);
    }
    // 只有计次任务需要 Redis 预扣与 SQL 流水。索引直接进入下方共同的受理事务，
    // 继续保留文档权限、幂等意图、Outbox、执行租约与并发检查。
    var quota = runtime.quotaType(task);
    if (quota.isPresent()) {
      String type = quota.get();
      repo.dayLimit(task.userId(), task.quotaDay(), settings.dailyLimit, true);
      String result = runtime.reserve(task, type);
      if (result.equals("LIMIT")) {
        jdbc.update(
          "UPDATE ai_task SET status='FAILED',step='REJECTED',error_code='DAILY_QUOTA_EXHAUSTED',finished_at=?,updated_at=? WHERE id=?",
          repo.ts(repo.now()),
          repo.ts(repo.now()),
          id
        );
        work.terminal(task, "FAILED", "DAILY_QUOTA_EXHAUSTED");
        repo.audit(task.userId(), "AI_TASK_REJECTED", id, requestId);
        return required(id, false);
      }
      if (!result.equals("RESERVED")) throw runtime.unavailable();
      // 预扣后崩溃仍保留 CREATED，由补偿扫描幂等确认，不在这里临时退款。
      repo.debit(id, task.userId(), task.quotaDay(), type);
    }
    jdbc.update(
      "UPDATE ai_task SET admitted=TRUE,status='QUEUED',step='QUEUED',updated_at=? WHERE id=?",
      repo.ts(repo.now()),
      id
    );
    repo.enqueue(required(id, false));
    repo.event(id, "status", Map.of());
    repo.audit(task.userId(), "AI_TASK_SUBMIT", id, requestId);
    return required(id, false);
  }

  /**
   * 读取必须存在的记录，缺失则抛业务异常。
   */
  private Task required(String id, boolean lock) {
    Task task = repo.find(id, lock);
    if (task == null) throw missing();
    return task;
  }

  /**
   * 构造记录不存在或不可访问的业务错误。
   */
  private ApiException missing() {
    return new ApiException(404, "TASK_NOT_FOUND", "任务不存在或无权访问");
  }

  /**
   * 读取并确认记录属于当前成员，隐藏不可访问对象的存在性。
   */
  private Task own(User user, String id, boolean lock) {
    Task task = required(id, lock);
    if (task.userId() != user.id) throw missing();
    return task;
  }

  /**
   * 检查任务所属账号是否仍启用。
   */
  private boolean ownerEnabled(Task task) {
    return Boolean.TRUE.equals(
      jdbc.queryForObject("SELECT status=1 FROM app_user WHERE id=?", Boolean.class, task.userId())
    );
  }

  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  public Detail detail(User user, String id) {
    Task task = own(user, id, false);
    return detail(task);
  }

  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  public Detail detail(Task task) {
    work.readable(task);
    return new Detail(
      summary(task),
      task.prompt(),
      task.result(),
      summary(task).mock(),
      task.output(),
      repo.steps(task.id()),
      repo.attempts(task.id()),
      work.citations(task),
      work.modelInfo(task)
    );
  }

  /**
   * 检查列表状态筛选值，防止把任意输入直接作为状态条件。
   */
  public String statusFilter(String value) {
    if (
      !value.isEmpty() &&
      !List.of(
        "CREATED",
        "QUEUED",
        "RUNNING",
        "CANCEL_REQUESTED",
        "RETRY_WAIT",
        "SUCCEEDED",
        "FAILED",
        "CANCELLED"
      ).contains(value)
    ) throw new ApiException(400, "BAD_TASK_STATUS", "任务状态无效");
    return value;
  }

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Page<Summary> list(User user, String status, int page, int size) {
    return repo.ownPage(user.id, statusFilter(status), page, size);
  }

  /**
   * 分页读取管理范围内的记录；管理视图与私人详情分开。
   */
  public Page<Operations> adminList(String status, int page, int size) {
    return repo.adminPage(statusFilter(status), page, size);
  }

  /**
   * 查询本人额度或调整指定成员额度，身份与路由决定可操作范围。
   */
  public Quota quota(User owner) {
    return runtime.locked(() -> {
      LocalDate day = runtime.day();
      int remaining = runtime.syncQuota(owner.id, day);
      return new Quota(
        day.toString(),
        settings.zone.toString(),
        repo.dayLimit(owner.id, day, settings.dailyLimit, false),
        repo.used(owner.id, day),
        remaining,
        day.plusDays(1).atStartOfDay(settings.zone).toInstant().toString(),
        true,
        "文档索引不限每日次数。计次后台任务受理即计次，失败或取消不退还，同一任务重试不重复计次",
        runtime.reserved(owner.id, day),
        repo.concurrency(owner.id, settings.userConcurrency)
      );
    });
  }

  /**
   * 提供执行服务当前可用性信息。
   */
  public Map<String, Object> workerStatus() {
    return runtime.locked(() ->
      Map.of(
        "online",
        runtimeWorkerCount() > 0,
        "workers",
        runtimeWorkerCount(),
        "mode",
        "MIXED",
        "protocol",
        4,
        "globalConcurrency",
        settings.globalConcurrency
      )
    );
  }

  /**
   * 读取调度侧观测到的 Worker 数量。
   */
  private int runtimeWorkerCount() {
    return jdbc.queryForObject(
      "SELECT COUNT(*) FROM ai_task WHERE queue_namespace=? AND status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>?",
      Integer.class,
      repo.namespace(),
      repo.ts(repo.now())
    ) > 0
      ? Math.max(1, workerHeartbeatCount())
      : workerHeartbeatCount();
  }

  /**
   * 读取仍在有效期内的 Worker 心跳数量。
   */
  private int workerHeartbeatCount() {
    return runtime.workerCount();
  }

  /**
   * 取消本人有权操作的记录，运行中工作与排队记录可能采用不同路径。
   */
  public Summary cancel(User user, String id, String requestId) {
    return runtime.locked(() -> {
      Task task = own(user, id, true);
      cancelTask(task, user.id, requestId);
      return summary(required(id, false));
    });
  }

  /**
   * 管理员执行运维取消，不能以此扩大私人正文的读取权限。
   */
  public Operations adminCancel(User actor, String id, String requestId) {
    return runtime.locked(() -> {
      cancelTask(required(id, true), actor.id, requestId);
      return repo.operations(id);
    });
  }

  /**
   * 根据当前任务状态处理取消，排队任务与运行任务有不同收敛路径。
   */
  private void cancelTask(Task task, long actor, String requestId) {
    if (terminal(task.status()) || task.status().equals("CANCEL_REQUESTED")) return;
    boolean running = task.status().equals("RUNNING");
    String status = running ? "CANCEL_REQUESTED" : "CANCELLED";
    jdbc.update(
      "UPDATE ai_task SET status=?,step=?,run_version=run_version+?,next_retry_at=NULL,finished_at=?,updated_at=? WHERE id=?",
      status,
      status,
      running ? 0 : 1,
      running ? null : repo.ts(repo.now()),
      repo.ts(repo.now()),
      task.id()
    );
    repo.event(task.id(), "status", Map.of());
    repo.audit(actor, "AI_TASK_CANCEL", task.id(), requestId);
    if (!running) work.terminal(task, status, null);
    if (!task.admitted()) {
      // 仅计次任务的未完成受理可能占用预扣额度，取消索引无需同步日配额。
      runtime
        .quotaType(task)
        .ifPresent(type -> runtime.syncQuota(task.userId(), task.quotaDay(), type));
    }
  }

  /**
   * 重试已有工作，沿用当前业务的状态与幂等规则。
   */
  public Summary retry(User user, String id, RetryBody body, String requestId) {
    return runtime.locked(() -> {
      Task task = own(user, id, true);
      if (body.runVersion() < task.runVersion()) return summary(task); // 丢失响应后重复重试，不再增加 attempt。
      if (
        body.runVersion() != task.runVersion() ||
        !task.admitted() ||
        !task.status().equals("FAILED")
      ) throw new ApiException(409, "TASK_NOT_RETRYABLE", "当前任务不可重试");
      if (task.attempt() >= task.maxAttempts()) throw new ApiException(
        409,
        "RETRY_LIMIT",
        "该任务已达到最大尝试次数，请按需新建任务"
      );
      planRetry(task, "MANUAL_RETRY", true);
      repo.audit(user.id, "AI_TASK_RETRY", id, requestId);
      return summary(required(id, false));
    });
  }

  /**
   * 检查回调是否来自当前有效执行者。
   */
  private boolean activeRun(Task task) {
    return List.of("RUNNING", "CANCEL_REQUESTED").contains(task.status());
  }

  // 版本隔离一次运行，随机 token 再隔离租约持有者；迟到进程不能提交新尝试的结果。
  /**
   * 要求回调的执行版本/租约仍有效，拒绝过期执行者。
   */
  private void requireRun(Task task, String worker, long version, String token) {
    if (
      task.runVersion() != version ||
      !Objects.equals(task.workerId(), worker) ||
      !Objects.equals(task.leaseToken(), token)
    ) throw new ApiException(409, "STALE_TASK_RUN", "任务执行版本或租约已失效");
  }

  /**
   * 构造未领取任务时的协议返回值。
   */
  private Claim notClaimed(Task task, boolean ack) {
    return new Claim(
      false,
      ack,
      task.id(),
      task.status(),
      task.runVersion(),
      null,
      0,
      task.attempt(),
      task.progress(),
      task.lastCallbackSeq(),
      null,
      null
    );
  }

  /**
   * 构造成功领取任务后的协议返回值。
   */
  private Claim claimed(Task task) {
    int remaining = (int) Math.max(1, Duration.between(repo.now(), task.leaseUntil()).getSeconds());
    return new Claim(
      true,
      false,
      task.id(),
      task.status(),
      task.runVersion(),
      task.leaseToken(),
      remaining,
      task.attempt(),
      task.progress(),
      task.lastCallbackSeq(),
      new Input(task.title(), task.prompt(), task.scenario(), task.durationSeconds()),
      work.payload(task)
    );
  }

  /**
   * 让 Worker 尝试领取任务，建立受执行版本和租约保护的运行身份。
   */
  public Claim claim(String id, ClaimBody body) {
    return runtime.locked(() -> {
      Task task = required(id, true);
      if (activeRun(task) && expired(task)) {
        expire(task);
        task = required(id, true);
      }
      if (
        task.attempt() != body.attempt() || task.dispatchVersion() != body.dispatchVersion()
      ) return notClaimed(task, true);
      if (
        (task.status().equals("QUEUED") ||
          (task.status().equals("RUNNING") && body.workerId().equals(task.workerId()))) &&
        !task.taskType().equals("MOCK")
      ) {
        try {
          work.payload(task);
        } catch (ApiException error) {
          complete(task, "FAILED", null, error.code);
          return notClaimed(required(id, false), true);
        }
      }
      if (task.status().equals("RUNNING")) return body.workerId().equals(task.workerId())
        ? claimed(task)
        : notClaimed(task, false);
      if (!task.status().equals("QUEUED")) return notClaimed(task, true);
      if (!ownerEnabled(task)) {
        cancelTask(task, task.userId(), null);
        return notClaimed(required(id, false), true);
      }
      runtime.repairLeases();
      int global = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ai_task WHERE queue_namespace=? AND status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>?",
        Integer.class,
        repo.namespace(),
        repo.ts(repo.now())
      );
      int user = jdbc.queryForObject(
        "SELECT COUNT(*) FROM ai_task WHERE queue_namespace=? AND user_id=? AND status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>?",
        Integer.class,
        repo.namespace(),
        task.userId(),
        repo.ts(repo.now())
      );
      String token = UUID.randomUUID().toString();
      Instant until = repo.now().plusSeconds(settings.leaseSeconds);
      if (
        global >= settings.globalConcurrency ||
        user >= repo.concurrency(task.userId(), settings.userConcurrency) ||
        !runtime.lease("ACQUIRE", task, token, until)
      ) {
        jdbc.update(
          "UPDATE ai_task SET status='RETRY_WAIT',step='WAITING_SLOT',error_code='SLOT_WAIT',next_retry_at=?,updated_at=? WHERE id=?",
          repo.ts(
            repo
              .now()
              .plusMillis(settings.slotWaitSeconds * 1000L + Math.floorMod(id.hashCode(), 500))
          ),
          repo.ts(repo.now()),
          id
        );
        repo.event(id, "status", Map.of());
        return notClaimed(required(id, false), true);
      }
      Task old = task;
      TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED) try {
              runtime.lease("RELEASE", old, token, until);
            } catch (Exception e) {
              log.warn("Lease rollback awaits reconciliation taskId={}", id);
            }
          }
        }
      );
      long version = task.runVersion() + 1;
      jdbc.update(
        "UPDATE ai_task SET status='RUNNING',step='PREPARING',worker_id=?,run_version=?,lease_token=?,lease_until=?,next_retry_at=NULL,started_at=?,finished_at=NULL,last_callback_seq=0,updated_at=? WHERE id=?",
        body.workerId(),
        version,
        token,
        repo.ts(until),
        repo.ts(repo.now()),
        repo.ts(repo.now()),
        id
      );
      jdbc.update(
        "INSERT INTO ai_task_attempt(task_id,attempt,run_version,worker_id,status,started_at) VALUES(?,?,?,?,'RUNNING',?)",
        id,
        task.attempt(),
        version,
        body.workerId(),
        repo.ts(repo.now())
      );
      work.started(required(id, false));
      repo.event(id, "status", Map.of());
      repo.audit(null, "AI_TASK_START", id, null);
      return claimed(required(id, false));
    });
  }

  /**
   * 比较任务租约截止时间与当前时刻，判断执行身份是否已经过期。
   */
  private boolean expired(Task task) {
    return task.leaseUntil() == null || !task.leaseUntil().isAfter(repo.now());
  }

  /**
   * 校验回调序号和执行身份，决定是否接受本次更新。
   */
  private Callback callback(Task task, boolean cancel, boolean ack) {
    return new Callback(task.status(), cancel, ack, settings.leaseSeconds);
  }

  /**
   * 接收 Worker 进度与步骤信息，保持已确认进度不倒退。
   */
  public Callback progress(String id, ProgressBody body) {
    return runtime.locked(() -> {
      Task task = required(id, true);
      if (!activeRun(task)) return callback(task, true, true);
      requireRun(task, body.workerId(), body.runVersion(), body.leaseToken());
      if (expired(task)) {
        expire(task);
        return callback(required(id, false), true, true);
      }
      if ((!ownerEnabled(task) || !work.canRead(task)) && task.status().equals("RUNNING")) {
        cancelTask(task, task.userId(), null);
        task = required(id, false);
      }
      if (task.status().equals("CANCEL_REQUESTED")) return callback(task, true, false);
      runtime.repairLeases();
      Instant until = repo.now().plusSeconds(settings.leaseSeconds);
      if (!runtime.lease("RENEW", task, body.leaseToken(), until)) throw runtime.unavailable();
      jdbc.update(
        "UPDATE ai_task SET lease_until=?,updated_at=? WHERE id=?",
        repo.ts(until),
        repo.ts(repo.now()),
        id
      );
      if (body.seq() <= task.lastCallbackSeq()) return callback(task, false, false);
      int progress = Math.max(task.progress(), body.progress());
      String step = body.progress() >= task.progress() ? body.step() : task.step();
      String delta = body.delta() == null ? "" : body.delta();
      String output = (task.output() == null ? "" : task.output()) + delta;
      // 仅模拟任务保留演示长度限制，真实模型输出遵循配置，不按固定字符数截断。
      if (task.taskType().equals("MOCK") && output.length() > 20000) throw new ApiException(
        400,
        "OUTPUT_LIMIT",
        "模拟输出超过限制"
      );
      jdbc.update(
        "UPDATE ai_task SET progress=?,step=?,last_callback_seq=?,output=? WHERE id=?",
        progress,
        step,
        body.seq(),
        output,
        id
      );
      jdbc.update(
        "INSERT INTO ai_task_step(task_id,step_key,attempt,progress,checkpoint,updated_at) VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE attempt=VALUES(attempt),progress=GREATEST(progress,VALUES(progress)),checkpoint=VALUES(checkpoint),updated_at=VALUES(updated_at)",
        id,
        step,
        task.attempt(),
        progress,
        "已确认进度 " + progress + "%",
        repo.ts(repo.now())
      );
      repo.event(id, "progress", Map.of());
      if (!delta.isEmpty()) repo.event(id, "delta", Map.of("text", delta));
      return callback(required(id, false), false, false);
    });
  }

  /**
   * 处理本次执行完成结果；先校验执行身份，再保存结果与最终状态。
   */
  public Callback finish(String id, FinishBody body) {
    return runtime.locked(() -> {
      Task task = required(id, true);
      if (!activeRun(task)) return callback(task, true, true);
      requireRun(task, body.workerId(), body.runVersion(), body.leaseToken());
      if (expired(task)) {
        expire(task);
        return callback(required(id, false), true, true);
      }
      String status =
        task.status().equals("CANCEL_REQUESTED") || !ownerEnabled(task) || !work.canRead(task)
          ? "CANCELLED"
          : body.status();
      if (
        status.equals("SUCCEEDED") && (body.result() == null || body.result().isBlank())
      ) throw new ApiException(400, "BAD_TASK_RESULT", "完成任务必须提供结果");
      if (
        task.taskType().equals("MOCK") && body.result() != null && body.result().length() > 20000
      ) throw new ApiException(400, "OUTPUT_LIMIT", "模拟结果超过限制");
      if (status.equals("FAILED")) {
        String reason = task.taskType().equals("MOCK")
          ? body.retryable()
            ? "MOCK_TRANSIENT"
            : "MOCK_FAILURE"
          : body.retryable()
            ? "AI_SERVICE_UNAVAILABLE"
            : "MODEL_UPSTREAM_FAILED";
        if (!task.taskType().equals("MOCK") && body.data() != null) {
          String code = String.valueOf(body.data().get("errorCode"));
          if (
            Set.of(
              "PDF_NO_TEXT",
              "PDF_PARSE_FAILED",
              "PDF_ENCRYPTED",
              "DOCUMENT_TOO_LARGE",
              "DOCUMENT_FILE_LIMIT",
              "DOCUMENT_PAGE_LIMIT",
              "DOCUMENT_TEXT_LIMIT",
              "DOCUMENT_CHUNK_LIMIT",
              "INDEX_TOO_LARGE",
              "AI_SERVICE_UNAVAILABLE",
              "MODEL_RATE_LIMIT",
              "MODEL_TOKEN_BUDGET",
              "MODEL_CONTEXT_LIMIT",
              "MODEL_AUTH_FAILED",
              "MODEL_UPSTREAM_FAILED",
              "SOURCE_CHANGED",
              "EMBEDDING_CHANGED",
              "OUTPUT_LIMIT"
            ).contains(code)
          ) reason = code;
        }
        planRetry(task, reason, body.retryable());
      } else complete(
        task,
        status,
        status.equals("SUCCEEDED") ? work.finish(task, body.result(), body.data()) : null,
        null
      );
      return callback(required(id, false), true, true);
    });
  }

  /**
   * 结束当前尝试记录；一次任务可以包含多次尝试。
   */
  private void finishAttempt(Task task, String status, String code) {
    jdbc.update(
      "UPDATE ai_task_attempt SET status=?,error_code=?,finished_at=? WHERE task_id=? AND attempt=? AND status='RUNNING'",
      status,
      code,
      repo.ts(repo.now()),
      task.id(),
      task.attempt()
    );
  }

  /**
   * 把任务收敛为终态，同时保存结果/错误、释放执行租约并记录事件。
   */
  private void complete(Task task, String status, String result, String error) {
    finishAttempt(task, status, error);
    work.terminal(task, status, error);
    jdbc.update(
      "UPDATE ai_task SET status=?,step=?,progress=?,result=?,error_code=?,lease_until=NULL,lease_token=NULL,next_retry_at=NULL,finished_at=?,updated_at=? WHERE id=?",
      status,
      status,
      status.equals("SUCCEEDED") ? 100 : task.progress(),
      result,
      error,
      repo.ts(repo.now()),
      repo.ts(repo.now()),
      task.id()
    );
    // 只释放当前执行身份对应的租约；过期Worker不能释放后来Worker的槽位。
    if (task.leaseToken() != null) runtime.lease("RELEASE", task, task.leaseToken(), repo.now());
    repo.event(task.id(), "status", Map.of());
    repo.audit(null, "AI_TASK_" + status, task.id(), null);
  }

  // 重试计划与事件先落库，再允许 Worker ACK 原消息；等待期间不持有运行槽位。
  /**
   * 持久化退避重试计划；等待期间释放执行槽位，超过尝试上限则失败。
   */
  private void planRetry(Task task, String reason, boolean retryable) {
    if (!retryable || task.attempt() >= task.maxAttempts()) {
      complete(task, "FAILED", null, reason);
      return;
    }
    finishAttempt(task, "FAILED", reason);
    // 指数退避限制重试频率，加少量任务相关抖动，降低同时重试形成的拥塞。
    long delay =
      Math.min(30, settings.retrySeconds * (1L << Math.min(5, task.attempt() - 1))) * 1000 +
      Math.floorMod(task.id().hashCode(), 400);
    jdbc.update(
      "UPDATE ai_task SET status='RETRY_WAIT',step='RETRY_WAIT',attempt=attempt+1,run_version=run_version+1,worker_id=NULL,lease_token=NULL,lease_until=NULL,last_callback_seq=0,error_code=?,next_retry_at=?,finished_at=NULL,updated_at=? WHERE id=?",
      reason,
      repo.ts(repo.now().plusMillis(delay)),
      repo.ts(repo.now()),
      task.id()
    );
    // 只释放当前执行身份对应的租约；过期Worker不能释放后来Worker的槽位。
    if (task.leaseToken() != null) runtime.lease("RELEASE", task, task.leaseToken(), repo.now());
    repo.event(task.id(), "status", Map.of());
    repo.audit(null, "AI_TASK_RETRY_PLANNED", task.id(), null);
  }

  /**
   * 处理租约到期的任务，按取消/账号状态与重试规则收敛。
   */
  private void expire(Task task) {
    if (task.status().equals("CANCEL_REQUESTED") || !ownerEnabled(task)) complete(
      task,
      "CANCELLED",
      null,
      "LEASE_EXPIRED"
    );
    else planRetry(task, "LEASE_EXPIRED", true);
  }

  /**
   * 核对过期执行、到期重试和未确认意图，推进可恢复的任务状态。
   */
  public void maintain() {
    runtime.locked(() -> {
      for (Task task : repo.matching(
        "status IN ('RUNNING','CANCEL_REQUESTED') AND (lease_until IS NULL OR lease_until<=?)",
        repo.ts(repo.now())
      ))
        expire(task);
      for (Task task : repo.matching(
        "status='RETRY_WAIT' AND next_retry_at<=?",
        repo.ts(repo.now())
      )) {
        if (!ownerEnabled(task)) {
          complete(task, "CANCELLED", null, null);
          continue;
        }
        jdbc.update(
          "UPDATE ai_task SET status='QUEUED',step='QUEUED',dispatch_version=dispatch_version+1,last_message_id=NULL,next_retry_at=NULL,updated_at=? WHERE id=?",
          repo.ts(repo.now()),
          task.id()
        );
        repo.enqueue(required(task.id(), false));
        repo.event(task.id(), "status", Map.of());
      }
      runtime.repairLeases();
      return null;
    });
    // CREATED已是持久意图；进程在额度确认前中断，维护任务仍可继续受理流程。
    for (Task task : repo.matching("status='CREATED'"))
      try {
        runtime.locked(() -> confirm(task.id(), null));
      } catch (Exception error) {
        log.warn(
          "AI confirmation deferred taskId={} reason={}",
          task.id(),
          error.getClass().getSimpleName()
        );
      }
  }

  /**
   * 持久化无法正常处理的消息信息，便于后续排查。
   */
  public void dead(DeadBody body) {
    runtime.transaction(() -> {
      jdbc.update(
        "INSERT IGNORE INTO ai_dead_message(namespace,message_id,reason,created_at) VALUES(?,?,?,?)",
        repo.namespace(),
        body.messageId(),
        body.reason(),
        repo.ts(repo.now())
      );
      return null;
    });
  }

  /**
   * 管理员调整用户额度/并发配置，同步当前日的配额投影。
   */
  public Quota editQuota(User actor, long user, QuotaBody body, String requestId) {
    runtime.locked(() -> {
      if (
        jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id=?", Integer.class, user) != 1
      ) throw new ApiException(404, "USER_NOT_FOUND", "用户不存在");
      jdbc.update(
        "INSERT INTO ai_user_quota(user_id,daily_limit,concurrency_limit) VALUES(?,?,?) ON DUPLICATE KEY UPDATE daily_limit=VALUES(daily_limit),concurrency_limit=VALUES(concurrency_limit)",
        user,
        body.dailyLimit(),
        body.concurrencyLimit()
      );
      jdbc.update(
        "INSERT INTO ai_quota_day(user_id,quota_day,daily_limit) VALUES(?,?,?) ON DUPLICATE KEY UPDATE daily_limit=VALUES(daily_limit)",
        user,
        runtime.day(),
        body.dailyLimit()
      );
      runtime.syncQuota(user, runtime.day());
      jdbc.update(
        "INSERT INTO audit_log(actor_id,action,target_user_id,request_id) VALUES(?,'AI_QUOTA_UPDATE',?,?)",
        actor.id,
        user,
        requestId
      );
      return null;
    });
    User target = new User();
    target.id = user;
    return quota(target);
  }
}
