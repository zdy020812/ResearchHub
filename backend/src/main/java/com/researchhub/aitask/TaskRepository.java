package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;

import java.sql.*;
import java.time.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class TaskRepository {
  private final JdbcTemplate jdbc;

  public TaskRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  private String time(ResultSet r, String key) throws SQLException {
    var value = r.getObject(key, LocalDateTime.class);
    return value == null ? null : value + "Z";
  }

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
        time(r, "finished_at"));
  }

  public Task find(String id, boolean lock) {
    return jdbc
        .query(
            "SELECT * FROM ai_task WHERE id=?" + (lock ? " FOR UPDATE" : ""), (r, n) -> map(r), id)
        .stream()
        .findFirst()
        .orElse(null);
  }

  public Task intent(long userId, String key) {
    return jdbc
        .query(
            "SELECT * FROM ai_task WHERE user_id=? AND idempotency_key=?",
            (r, n) -> map(r),
            userId,
            key)
        .stream()
        .findFirst()
        .orElseThrow();
  }

  public void insert(String id, long userId, String key, String hash, Input input, LocalDate day) {
    jdbc.update(
        "INSERT INTO"
            + " ai_task(id,user_id,idempotency_key,request_hash,title,prompt,mock_scenario,duration_seconds,quota_day,status)"
            + " VALUES(?,?,?,?,?,?,?,?,?,'QUEUED')",
        id,
        userId,
        key,
        hash,
        input.title(),
        input.prompt(),
        input.scenario(),
        input.durationSeconds(),
        day);
  }

  public int dayLimit(long userId, LocalDate day, int defaultLimit, boolean create) {
    if (create)
      jdbc.update(
          "INSERT IGNORE INTO ai_quota_day(user_id,quota_day,daily_limit) VALUES(?,?,?)",
          userId,
          day,
          defaultLimit);
    return jdbc
        .query(
            "SELECT daily_limit FROM ai_quota_day WHERE user_id=? AND quota_day=?",
            (r, n) -> r.getInt(1),
            userId,
            day)
        .stream()
        .findFirst()
        .orElse(defaultLimit);
  }

  public int used(long userId, LocalDate day) {
    return jdbc.queryForObject(
        "SELECT COALESCE(SUM(amount),0) FROM quota_ledger WHERE user_id=? AND day=? AND"
            + " quota_type='DAILY_TASK' AND operation='DEBIT'",
        Integer.class,
        userId,
        day);
  }

  public void debit(String id, long userId, LocalDate day) {
    jdbc.update(
        "INSERT INTO quota_ledger(task_id,user_id,quota_type,operation,amount,day)"
            + " VALUES(?,?,'DAILY_TASK','DEBIT',1,?)",
        id,
        userId,
        day);
  }

  public void audit(Long actor, String action, String id, String requestId) {
    jdbc.update(
        "INSERT INTO audit_log(actor_id,action,task_id,request_id) VALUES(?,?,?,?)",
        actor,
        action,
        id,
        requestId);
  }

  public Page<Summary> ownPage(long userId, String status, int page, int size) {
    String where = "user_id=?";
    List<Object> args = new ArrayList<>(List.of(userId));
    if (!status.isEmpty()) {
      where += " AND status=?";
      args.add(status);
    }
    long total =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM ai_task WHERE " + where, Long.class, args.toArray());
    args.add(size);
    args.add((long) (page - 1) * size);
    var rows =
        jdbc.query(
            "SELECT"
                + " id,title,status,progress,step,mock_scenario,duration_seconds,quota_day,created_at,started_at,finished_at,error_code"
                + " FROM ai_task WHERE "
                + where
                + " ORDER BY created_at DESC,id DESC LIMIT ? OFFSET ?",
            (r, n) ->
                new Summary(
                    r.getString("id"),
                    r.getString("title"),
                    r.getString("status"),
                    r.getInt("progress"),
                    r.getString("step"),
                    r.getString("mock_scenario"),
                    r.getInt("duration_seconds"),
                    r.getString("quota_day"),
                    time(r, "created_at"),
                    time(r, "started_at"),
                    time(r, "finished_at"),
                    r.getString("error_code")),
            args.toArray());
    return new Page<>(rows, total, page, size);
  }

  public Operations operations(String id) {
    return jdbc
        .query(
            "SELECT"
                + " t.id,t.status,t.progress,t.step,t.attempt,t.run_version,t.error_code,t.created_at,t.started_at,t.finished_at,u.nickname,u.email"
                + " FROM ai_task t JOIN app_user u ON u.id=t.user_id WHERE t.id=?",
            (r, n) -> ops(r),
            id)
        .stream()
        .findFirst()
        .orElse(null);
  }

  private Operations ops(ResultSet r) throws SQLException {
    String nickname = r.getString("nickname");
    return new Operations(
        r.getString("id"),
        nickname.isBlank() ? r.getString("email") : nickname,
        r.getString("status"),
        r.getInt("progress"),
        r.getString("step"),
        r.getInt("attempt"),
        r.getLong("run_version"),
        r.getString("error_code"),
        time(r, "created_at"),
        time(r, "started_at"),
        time(r, "finished_at"));
  }

  public Page<Operations> adminPage(String status, int page, int size) {
    String where = status.isEmpty() ? "" : " WHERE t.status=?";
    List<Object> args = new ArrayList<>();
    if (!status.isEmpty()) args.add(status);
    long total =
        jdbc.queryForObject("SELECT COUNT(*) FROM ai_task t" + where, Long.class, args.toArray());
    args.add(size);
    args.add((long) (page - 1) * size);
    // 运维查询明确不投影私人标题、提示词或结果，不能复用本人详情 DTO。
    var rows =
        jdbc.query(
            "SELECT"
                + " t.id,t.status,t.progress,t.step,t.attempt,t.run_version,t.error_code,t.created_at,t.started_at,t.finished_at,u.nickname,u.email"
                + " FROM ai_task t JOIN app_user u ON u.id=t.user_id"
                + where
                + " ORDER BY t.created_at DESC,t.id DESC LIMIT ? OFFSET ?",
            (r, n) -> ops(r),
            args.toArray());
    return new Page<>(rows, total, page, size);
  }
}
