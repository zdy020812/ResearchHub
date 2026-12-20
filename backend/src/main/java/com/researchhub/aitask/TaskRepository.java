package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 后台任务的 SQL 仓储。保存任务、尝试、步骤、额度流水、事件和 Outbox。查找方法始终带当前命名空间；读写 SQL 与不可变 Task record 之间的映射集中在这里。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Repository
public class TaskRepository {

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final Clock clock;
  private final String prefix;

  /**
   * 返回当前数据隔离前缀，查询和 Redis Key 必须使用一致作用域。
   */
  public String namespace() {
    return prefix;
  }

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskRepository(
    JdbcTemplate jdbc,
    ObjectMapper json,
    @Qualifier("aiTaskClock") Clock clock,
    @Value("${app.redis-prefix}") String prefix
  ) {
    this.jdbc = jdbc;
    this.json = json;
    this.clock = clock;
    this.prefix = prefix;
  }

  /**
   * 取得当前业务时刻，便于测试替换时间来源。
   */
  public Instant now() {
    return clock.instant();
  }

  /**
   * 将绝对时刻转换成 JDBC Timestamp。
   */
  public Timestamp ts(Instant time) {
    return time == null ? null : Timestamp.from(time);
  }

  /**
   * 把数据库时间转换为绝对时刻，注意 UTC 解释方式。
   */
  public Instant instant(ResultSet r, String key) throws SQLException {
    var value = r.getObject(key, LocalDateTime.class);
    return value == null ? null : value.toInstant(ZoneOffset.UTC);
  }

  /**
   * 将数据库时间转换成接口时间文本。
   */
  private String time(ResultSet r, String key) throws SQLException {
    return iso(instant(r, key));
  }

  /**
   * 把底层行/通用数据转换为模块需要的类型。
   */
  private Task map(ResultSet r) throws SQLException {
    return new Task(
      r.getString("id"),
      r.getLong("user_id"),
      r.getString("idempotency_key"),
      r.getString("request_hash"),
      r.getString("title"),
      r.getString("prompt"),
      r.getString("mock_scenario"),
      r.getInt("duration_seconds"),
      r.getObject("quota_day", LocalDate.class),
      r.getString("status"),
      r.getInt("progress"),
      r.getString("step"),
      r.getInt("attempt"),
      r.getLong("run_version"),
      r.getString("worker_id"),
      r.getString("result"),
      r.getString("error_code"),
      time(r, "created_at"),
      time(r, "started_at"),
      time(r, "finished_at"),
      r.getString("queue_namespace"),
      r.getBoolean("admitted"),
      r.getInt("max_attempts"),
      r.getLong("dispatch_version"),
      r.getString("lease_token"),
      instant(r, "lease_until"),
      instant(r, "next_retry_at"),
      r.getString("last_message_id"),
      instant(r, "last_dispatched_at"),
      r.getLong("last_callback_seq"),
      r.getLong("event_seq"),
      r.getString("output"),
      r.getString("task_type"),
      r.getString("work_json")
    );
  }

  /**
   * 按查找条件读取已有记录；不存在时的空值/异常规则由调用方处理。
   */
  public Task find(String id, boolean lock) {
    return jdbc
      .query(
        "SELECT * FROM ai_task WHERE id=? AND queue_namespace=?" + (lock ? " FOR UPDATE" : ""),
        (r, n) -> map(r),
        id,
        prefix
      )
      .stream()
      .findFirst()
      .orElse(null);
  }

  /**
   * 保存任务所对应的业务意图，使后台执行可以恢复。
   */
  public Task intent(long user, String key) {
    return jdbc
      .query(
        "SELECT * FROM ai_task WHERE user_id=? AND idempotency_key=? AND queue_namespace=?",
        (r, n) -> map(r),
        user,
        key,
        prefix
      )
      .stream()
      .findFirst()
      .orElseThrow();
  }

  /**
   * 执行插入并取得生成主键，调用者用它关联后续记录。
   */
  public void insert(
    String id,
    long user,
    String key,
    String hash,
    Input input,
    LocalDate day,
    int maxAttempts
  ) {
    jdbc.update(
      "INSERT INTO ai_task(id,user_id,idempotency_key,request_hash,title,prompt,mock_scenario,duration_seconds,quota_day,status,step,queue_namespace,admitted,max_attempts,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,'CREATED','CONFIRMING',?,FALSE,?,?,?)",
      id,
      user,
      key,
      hash,
      input.title(),
      input.prompt(),
      input.scenario(),
      input.durationSeconds(),
      day,
      prefix,
      maxAttempts,
      ts(now()),
      ts(now())
    );
  }

  /**
   * 读取用户自定义额度，未配置时使用默认值。
   */
  public int configuredLimit(long user, int fallback) {
    return jdbc
      .query("SELECT daily_limit FROM ai_user_quota WHERE user_id=?", (r, n) -> r.getInt(1), user)
      .stream()
      .findFirst()
      .orElse(fallback);
  }

  /**
   * 读取用户并发上限，未配置时使用默认值。
   */
  public int concurrency(long user, int fallback) {
    return jdbc
      .query(
        "SELECT concurrency_limit FROM ai_user_quota WHERE user_id=?",
        (r, n) -> r.getInt(1),
        user
      )
      .stream()
      .findFirst()
      .orElse(fallback);
  }

  /**
   * 读取对应业务日的额度设置，并按参数决定是否初始化。
   */
  public int dayLimit(long user, LocalDate day, int fallback, boolean create) {
    if (create) jdbc.update(
      "INSERT IGNORE INTO ai_quota_day(user_id,quota_day,daily_limit) VALUES(?,?,?)",
      user,
      day,
      configuredLimit(user, fallback)
    );
    return jdbc
      .query(
        "SELECT daily_limit FROM ai_quota_day WHERE user_id=? AND quota_day=?",
        (r, n) -> r.getInt(1),
        user,
        day
      )
      .stream()
      .findFirst()
      .orElse(configuredLimit(user, fallback));
  }

  /**
   * 从扣减流水汇总已使用次数，按用户、日期和额度类型区分。
   */
  public int used(long user, LocalDate day) {
    return used(user, day, "DAILY_TASK");
  }

  /**
   * 从扣减流水汇总已使用次数，按用户、日期和额度类型区分。
   */
  public int used(long user, LocalDate day, String type) {
    // 保留旧版索引扣减流水供历史追踪，但按当前计次规则汇总时排除这些索引记录。
    return jdbc.queryForObject(
      "SELECT COALESCE(SUM(l.amount),0) FROM quota_ledger l JOIN ai_task t ON t.id=l.task_id WHERE l.user_id=? AND l.day=? AND l.quota_type=? AND l.operation='DEBIT' AND t.task_type<>'INDEX_DOCUMENT'",
      Integer.class,
      user,
      day,
      type
    );
  }

  /**
   * 记录一次额度扣减，用唯一约束避免重试重复计次。
   */
  public void debit(String id, long user, LocalDate day) {
    debit(id, user, day, "DAILY_TASK");
  }

  /**
   * 记录一次额度扣减，用唯一约束避免重试重复计次。
   */
  public void debit(String id, long user, LocalDate day, String type) {
    jdbc.update(
      "INSERT IGNORE INTO quota_ledger(task_id,user_id,quota_type,operation,amount,day) VALUES(?,?,?,'DEBIT',1,?)",
      id,
      user,
      type,
      day
    );
  }

  /**
   * 记录操作者、动作和请求标识，供操作追踪；与普通调试日志用途不同。
   */
  public void audit(Long actor, String action, String id, String requestId) {
    jdbc.update(
      "INSERT INTO audit_log(actor_id,action,task_id,request_id) VALUES(?,?,?,?)",
      actor,
      action,
      id,
      requestId
    );
  }

  /**
   * 把需要投递的任务写入持久化 Outbox。
   */
  public void enqueue(Task task) {
    outbox(task, "TASK", 0);
  }

  /**
   * 保存待发布工作，保证业务事务提交后仍可以补发。
   */
  private void outbox(Task task, String kind, long seq) {
    jdbc.update(
      "INSERT INTO ai_outbox(id,namespace,task_id,kind,attempt,dispatch_version,event_seq,next_retry_at,created_at) VALUES(?,?,?,?,?,?,?,?,?)",
      UUID.randomUUID().toString(),
      prefix,
      task.id(),
      kind,
      task.attempt(),
      task.dispatchVersion(),
      seq,
      ts(now()),
      ts(now())
    );
  }

  /**
   * 把输入编码成当前存储/传输格式；结合返回类型分辨 JSON 序列化与密码编码。
   */
  public String encode(Object value) {
    try {
      return json.writeValueAsString(value);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 读取或记录业务事件；结合当前方法参数和 SQL 区分具体方向。
   */
  public void event(String id, String type, Map<String, Object> extra) {
    jdbc.update("UPDATE ai_task SET event_seq=event_seq+1 WHERE id=?", id);
    Task task = find(id, false);
    Map<String, Object> payload = new LinkedHashMap<>();
    payload.put("task", summary(task));
    payload.putAll(extra);
    jdbc.update(
      "INSERT INTO ai_task_event(task_id,seq,type,payload,created_at) VALUES(?,?,?,?,?)",
      id,
      task.eventSeq(),
      type,
      encode(payload),
      ts(now())
    );
    outbox(task, "EVENT", task.eventSeq());
  }

  /**
   * 提供任务事件查询/订阅；根据返回类型区分事件 Key 与 HTTP 长连接。
   */
  public List<Event> events(String id, long after, long through) {
    return jdbc.query(
      "SELECT seq,type,payload FROM ai_task_event WHERE task_id=? AND seq>? AND seq<=? ORDER BY seq LIMIT 256",
      (r, n) -> new Event(r.getLong(1), r.getString(2), r.getString(3)),
      id,
      after,
      through
    );
  }

  /**
   * 读取有限数量的最近事件，供断线恢复与快照衔接使用。
   */
  public List<Event> recentEvents(String id, long through) {
    var rows = jdbc.query(
      "SELECT seq,type,payload FROM ai_task_event WHERE task_id=? AND seq<=? ORDER BY seq DESC LIMIT 256",
      (r, n) -> new Event(r.getLong(1), r.getString(2), r.getString(3)),
      id,
      through
    );
    Collections.reverse(rows);
    return rows;
  }

  /**
   * 按受控条件查询当前命名空间的任务集合，供维护逻辑扫描。
   */
  public List<Task> matching(String where, Object... args) {
    var values = new ArrayList<Object>();
    values.add(prefix);
    values.addAll(Arrays.asList(args));
    return jdbc.query(
      "SELECT * FROM ai_task WHERE queue_namespace=? AND " + where + " ORDER BY created_at,id",
      (r, n) -> map(r),
      values.toArray()
    );
  }

  /**
   * 查询当前成员自己的任务分页。
   */
  public Page<Summary> ownPage(long user, String status, int page, int size) {
    String where = "queue_namespace=? AND user_id=? AND (admitted=TRUE OR status='CREATED')";
    var args = new ArrayList<Object>(List.of(prefix, user));
    if (!status.isEmpty()) {
      where += " AND status=?";
      args.add(status);
    }
    long total = jdbc.queryForObject(
      "SELECT COUNT(*) FROM ai_task WHERE " + where,
      Long.class,
      args.toArray()
    );
    args.add(size);
    args.add((long) (page - 1) * size);
    var rows = jdbc.query(
      "SELECT * FROM ai_task WHERE " + where + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
      (r, n) -> summary(map(r)),
      args.toArray()
    );
    return new Page<>(rows, total, page, size);
  }

  /**
   * 把 SQL 行转换为运维视图。
   */
  private Operations ops(ResultSet r) throws SQLException {
    String nickname = r.getString("nickname");
    return new Operations(
      r.getString("id"),
      nickname.isBlank() ? r.getString("email") : nickname,
      r.getLong("user_id"),
      r.getString("status"),
      r.getInt("progress"),
      r.getString("step"),
      r.getInt("attempt"),
      r.getInt("max_attempts"),
      r.getLong("run_version"),
      r.getString("error_code"),
      time(r, "created_at"),
      time(r, "started_at"),
      time(r, "finished_at"),
      time(r, "next_retry_at"),
      time(r, "lease_until"),
      r.getBoolean("admitted")
    );
  }

  private static final String OPS =
    "SELECT t.id,t.user_id,t.status,t.progress,t.step,t.attempt,t.max_attempts,t.run_version,t.error_code,t.created_at,t.started_at,t.finished_at,t.next_retry_at,t.lease_until,t.admitted,u.nickname,u.email FROM ai_task t JOIN app_user u ON u.id=t.user_id";

  /**
   * 读取任务运维信息，不把私人输入/结果当作管理列表字段。
   */
  public Operations operations(String id) {
    return jdbc
      .query(OPS + " WHERE t.id=? AND t.queue_namespace=?", (r, n) -> ops(r), id, prefix)
      .stream()
      .findFirst()
      .orElse(null);
  }

  /**
   * 查询管理员可见的运维分页。
   */
  public Page<Operations> adminPage(String status, int page, int size) {
    String where = " WHERE t.queue_namespace=? AND (t.admitted=TRUE OR t.status='CREATED')";
    var args = new ArrayList<Object>(List.of(prefix));
    if (!status.isEmpty()) {
      where += " AND t.status=?";
      args.add(status);
    }
    long total = jdbc.queryForObject(
      "SELECT COUNT(*) FROM ai_task t" + where,
      Long.class,
      args.toArray()
    );
    args.add(size);
    args.add((long) (page - 1) * size);
    // 管理员投影不包含标题、提示词、检查点输出或结果。
    var rows = jdbc.query(
      OPS + where + " ORDER BY t.created_at DESC,t.id DESC LIMIT ? OFFSET ?",
      (r, n) -> ops(r),
      args.toArray()
    );
    return new Page<>(rows, total, page, size);
  }

  /**
   * 读取任务已确认的步骤与检查点。
   */
  public List<Map<String, Object>> steps(String id) {
    return jdbc.query(
      "SELECT step_key,attempt,progress,checkpoint FROM ai_task_step WHERE task_id=? ORDER BY progress",
      (r, n) ->
        Map.<String, Object>of(
          "step",
          r.getString(1),
          "attempt",
          r.getInt(2),
          "progress",
          r.getInt(3),
          "checkpoint",
          r.getString(4)
        ),
      id
    );
  }

  /**
   * 读取各次执行尝试，帮助区分整个任务和某一次运行。
   */
  public List<Map<String, Object>> attempts(String id) {
    return jdbc.query(
      "SELECT attempt,run_version,status,error_code,started_at,finished_at FROM ai_task_attempt WHERE task_id=? ORDER BY attempt",
      (r, n) -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("attempt", r.getInt(1));
        m.put("runVersion", r.getLong(2));
        m.put("status", r.getString(3));
        m.put("errorCode", r.getString(4));
        m.put("startedAt", time(r, "started_at"));
        m.put("finishedAt", time(r, "finished_at"));
        return m;
      },
      id
    );
  }
}
