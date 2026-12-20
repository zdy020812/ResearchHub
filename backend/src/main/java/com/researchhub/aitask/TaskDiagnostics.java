package com.researchhub.aitask;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 调度运维数据查询。汇总任务分布、Worker/并发运行信息及用户额度配置；供管理接口诊断，避免通过运维页面直接泄露成员的私人任务正文。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class TaskDiagnostics {

  private final TaskRuntime runtime;
  private final TaskSettings settings;
  private final TaskRepository repo;
  private final JdbcTemplate jdbc;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskDiagnostics(
    TaskRuntime runtime,
    TaskSettings settings,
    TaskRepository repo,
    JdbcTemplate jdbc
  ) {
    this.runtime = runtime;
    this.settings = settings;
    this.repo = repo;
    this.jdbc = jdbc;
  }

  /**
   * 构造当前状态快照/运行概况，供恢复或运维查询。
   */
  public Map<String, Object> snapshot() {
    try {
      return runtime.locked(() -> {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ready", true);
        result.put("globalLimit", settings.globalConcurrency);
        result.put("userDefaultLimit", settings.userConcurrency);
        result.put(
          "running",
          jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_task WHERE queue_namespace=? AND status IN ('RUNNING','CANCEL_REQUESTED') AND lease_until>?",
            Integer.class,
            repo.namespace(),
            repo.ts(repo.now())
          )
        );
        result.put("queued", count("status='QUEUED'"));
        result.put("waiting", count("status='RETRY_WAIT'"));
        result.put("confirming", count("status='CREATED'"));
        result.put(
          "outboxPending",
          jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_outbox WHERE namespace=? AND status='PENDING'",
            Long.class,
            repo.namespace()
          )
        );
        result.put(
          "deadMessages",
          jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_dead_message WHERE namespace=?",
            Long.class,
            repo.namespace()
          )
        );
        result.put(
          "recoveries",
          jdbc.queryForObject(
            "SELECT recovery_count FROM ai_runtime WHERE namespace=?",
            Long.class,
            repo.namespace()
          )
        );
        result.put("workers", runtime.workerCount());
        return result;
      });
    } catch (Exception e) {
      return Map.of(
        "ready",
        false,
        "globalLimit",
        settings.globalConcurrency,
        "userDefaultLimit",
        settings.userConcurrency
      );
    }
  }

  /**
   * 查询当前条件下的记录数量。
   */
  private long count(String where) {
    return jdbc.queryForObject(
      "SELECT COUNT(*) FROM ai_task WHERE queue_namespace=? AND " + where,
      Long.class,
      repo.namespace()
    );
  }

  /**
   * 返回内部执行协议和租约参数，供 Worker 协调兼容性。
   */
  public Map<String, Object> protocol() {
    return Map.of("protocol", 4, "leaseSeconds", settings.leaseSeconds);
  }

  /**
   * 按筛选条件查询成员及运维配置信息。
   */
  public Map<String, Object> users(String search, int page, int size) {
    String filter = "%" + search + "%";
    long total = jdbc.queryForObject(
      "SELECT COUNT(*) FROM app_user WHERE email LIKE ? OR nickname LIKE ?",
      Long.class,
      filter,
      filter
    );
    // 管理视图与本人额度使用同一口径，旧版索引流水仍保留但不占用当前每日次数。
    var rows = jdbc.query(
      "SELECT u.id,u.email,u.nickname,u.status,COALESCE(d.daily_limit,q.daily_limit,?) daily_limit,COALESCE(q.concurrency_limit,?) concurrency_limit,(SELECT COALESCE(SUM(l.amount),0) FROM quota_ledger l JOIN ai_task t ON t.id=l.task_id WHERE l.user_id=u.id AND l.day=? AND l.quota_type='DAILY_TASK' AND l.operation='DEBIT' AND t.task_type<>'INDEX_DOCUMENT') used FROM app_user u LEFT JOIN ai_user_quota q ON q.user_id=u.id LEFT JOIN ai_quota_day d ON d.user_id=u.id AND d.quota_day=? WHERE u.email LIKE ? OR u.nickname LIKE ? ORDER BY u.id LIMIT ? OFFSET ?",
      (r, n) ->
        Map.<String, Object>of(
          "userId",
          r.getLong("id"),
          "email",
          r.getString("email"),
          "owner",
          r.getString("nickname").isBlank() ? r.getString("email") : r.getString("nickname"),
          "enabled",
          r.getInt("status") == 1,
          "dailyLimit",
          r.getInt("daily_limit"),
          "concurrencyLimit",
          r.getInt("concurrency_limit"),
          "used",
          r.getInt("used")
        ),
      settings.dailyLimit,
      settings.userConcurrency,
      runtime.day(),
      runtime.day(),
      filter,
      filter,
      size,
      (long) (page - 1) * size
    );
    return Map.of("items", rows, "total", total, "page", page, "size", size);
  }
}
