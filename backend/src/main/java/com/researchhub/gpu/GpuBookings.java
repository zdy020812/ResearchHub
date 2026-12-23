package com.researchhub.gpu;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 连续 GPU 预约业务。把一个实验映射到多个底层时段，结合 SQL 意图、用户时间占用、Redis Lua 预占及 Stream 确认。重点阅读整段成功/失败、续约冲突回滚、取消与提前结束的释放逻辑。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class GpuBookings {

  final JdbcTemplate db;
  final StringRedisTemplate redis;
  final TransactionTemplate tx;
  final GpuClock clock;
  final String ns;
  final boolean realOnly;
  final DefaultRedisScript<List> dispatch = script("gpu_dispatch");
  final DefaultRedisScript<List> rangeDispatch = script("gpu_dispatch_range");
  final DefaultRedisScript<Long> holdRange = new DefaultRedisScript<>();
  final DefaultRedisScript<List> receive = script("gpu_receive");
  final DefaultRedisScript<Long> release = new DefaultRedisScript<>(
    "for i=1,#KEYS do if redis.call('GET',KEYS[i])==ARGV[1] then redis.call('DEL',KEYS[i]) end end;return 1",
    Long.class
  );

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public GpuBookings(
    JdbcTemplate db,
    StringRedisTemplate redis,
    TransactionTemplate tx,
    GpuClock clock,
    @Value("${app.redis-prefix}") String ns,
    @Value("${app.gpu-real-only:false}") boolean realOnly
  ) {
    this.db = db;
    this.redis = redis;
    this.tx = tx;
    this.clock = clock;
    this.ns = ns;
    this.realOnly = realOnly;
    holdRange.setLocation(new ClassPathResource("redis/gpu_hold_range.lua"));
    holdRange.setResultType(Long.class);
  }

  /**
   * 从 classpath 加载 Lua 文件并声明结果类型，redis.execute 据此转换脚本返回值。
   */
  static DefaultRedisScript<List> script(String name) {
    var s = new DefaultRedisScript<List>();
    s.setLocation(new ClassPathResource("redis/" + name + ".lua"));
    s.setResultType(List.class);
    return s;
  }

  /**
   * 将绝对时刻转换成 JDBC Timestamp。
   */
  /**
   * 把数据库时间转换为绝对时刻，注意 UTC 解释方式。
   */
  Timestamp ts(Instant i) {
    return Timestamp.from(i);
  }

  static Instant instant(Object o) {
    return o instanceof Timestamp t ? t.toInstant() : ((LocalDateTime) o).toInstant(ZoneOffset.UTC);
  }

  /**
   * 取得当前命名空间的任务消息 Stream 键。
   */
  /**
   * 返回预约 Stream 的消费组名称。
   */
  String stream() {
    return ns + "gpu:booking:stream";
  }

  String group() {
    return ns + "gpu-bookings";
  }

  /**
   * 构造显卡某底层时段的占用键。
   */
  /**
   * 构造某用户在某时刻的占用键，阻止跨卡重复预约同一时段。
   */
  String slotKey(String id) {
    return ns + "gpu:booking:slot:" + id;
  }

  String claimKey(long user, Instant at) {
    return ns + "gpu:booking:claim:" + user + ":" + at.getEpochSecond();
  }

  /**
   * 检查管理员身份，供管理操作复用权限边界。
   */
  void admin(User u) {
    if (u.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
  }

  /**
   * 读取预约事实或构造任务预留键，具体以返回类型为准。
   */
  Map<String, Object> reservation(String id) {
    return db
      .queryForList("SELECT * FROM gpu_reservation WHERE namespace=? AND id=?", ns, id)
      .stream()
      .findFirst()
      .orElseThrow(() -> new ApiException(404, "BOOKING_NOT_FOUND", "预约不存在"));
  }

  /**
   * 检查预约所属用户；走管理路径时还要求管理员身份。
   */
  void owner(User u, Map<String, Object> r, boolean administration) {
    if (!Objects.equals(((Number) r.get("user_id")).longValue(), u.id)) {
      if (!administration) throw new ApiException(403, "FORBIDDEN", "只能操作自己的预约");
      admin(u);
    }
  }

  /**
   * 记录操作者、动作和请求标识，供操作追踪；与普通调试日志用途不同。
   */
  void audit(User u, String action, String request) {
    db.update(
      "INSERT INTO audit_log(actor_id,action,request_id) VALUES(?,?,?)",
      u.id,
      action,
      request
    );
  }

  /**
   * 在数据库事务锁内执行传入的工作函数，保护共享状态的并发检查与写入。
   */
  <T> T locked(Supplier<T> work) {
    return tx.execute(status -> {
      db.update(
        "INSERT INTO gpu_runtime(namespace,epoch) VALUES(?,?) ON DUPLICATE KEY UPDATE namespace=VALUES(namespace)",
        ns,
        UUID.randomUUID().toString()
      );
      String epoch = db.queryForObject(
        "SELECT epoch FROM gpu_runtime WHERE namespace=? FOR UPDATE",
        String.class,
        ns
      );
      ready(epoch);
      return work.get();
    });
  }

  /**
   * 报告当前能力是否就绪，调用方据此决定是否允许后续操作。
   */
  void ready(String epoch) {
    if (
      epoch.equals(redis.opsForValue().get(ns + "gpu:booking:epoch")) &&
      redis.type(stream()) == org.springframework.data.redis.connection.DataType.STREAM
    ) return;
    // 在命名空间 SQL 控制行内，从数据库事实重建；不能将 Redis 丢失视为全部空闲。
    try (
      var cursor = redis.scan(
        ScanOptions.scanOptions()
          .match(ns + "gpu:booking:*")
          .count(100)
          .build()
      )
    ) {
      var keys = new ArrayList<String>();
      cursor.forEachRemaining(keys::add);
      if (!keys.isEmpty()) redis.delete(keys);
    }
    redis.execute(
      new DefaultRedisScript<>(
        "redis.call('XGROUP','CREATE',KEYS[1],ARGV[1],'0','MKSTREAM');return 1",
        Long.class
      ),
      List.of(stream()),
      group()
    );
    for (var r : db.queryForList(
      "SELECT * FROM gpu_reservation WHERE namespace=? AND status='CONFIRMED' AND end_at>?",
      ns,
      ts(clock.now())
    ))
      mirror(r);
    db.update(
      "UPDATE gpu_outbox o JOIN gpu_reservation r ON r.id=o.reservation_id SET o.status='PENDING' WHERE o.namespace=? AND r.status='PENDING'",
      ns
    );
    redis.opsForValue().set(ns + "gpu:booking:epoch", epoch);
  }

  /**
   * 读取一个连续预约覆盖的全部底层时段。
   */
  List<Map<String, Object>> footprint(Map<String, Object> r) {
    var rows = db.queryForList(
      "SELECT s.* FROM gpu_reservation_slot m JOIN gpu_slot s ON s.id=m.slot_id AND s.namespace=m.namespace WHERE m.namespace=? AND m.reservation_id=? ORDER BY s.start_at,s.id",
      ns,
      r.get("id")
    );
    // 保留历史单时段数据及旧客户端的兼容读取。
    return rows.isEmpty()
      ? db.queryForList("SELECT * FROM gpu_slot WHERE namespace=? AND id=?", ns, r.get("slot_id"))
      : rows;
  }

  /**
   * 为预约覆盖的设备时段和用户时段构造 Redis 占用键集合。
   */
  List<String> footprintKeys(Map<String, Object> r, List<Map<String, Object>> slots) {
    var keys = new ArrayList<String>();
    for (var slot : slots) keys.add(slotKey((String) slot.get("id")));
    for (var slot : slots)
      keys.add(claimKey(((Number) r.get("user_id")).longValue(), instant(slot.get("start_at"))));
    return keys;
  }

  /**
   * 把 SQL 中有效预约的占用事实镜像到 Redis。
   */
  void mirror(Map<String, Object> r) {
    long ttl = Math.max(
      60,
      Duration.between(clock.now(), instant(r.get("end_at"))).getSeconds() + 3600
    );
    for (String key : footprintKeys(r, footprint(r)))
      redis.opsForValue().set(key, (String) r.get("id"), Duration.ofSeconds(ttl));
  }

  /**
   * 检查连续实验的起止时间、粒度和允许时长。
   */
  void validatePeriod(Instant from, Instant to) {
    if (
      from == null ||
      to == null ||
      from.getNano() != 0 ||
      to.getNano() != 0 ||
      from.getEpochSecond() % 1800 != 0 ||
      to.getEpochSecond() % 1800 != 0 ||
      !to.isAfter(from) ||
      Duration.between(from, to).compareTo(Duration.ofDays(7)) > 0
    ) throw new ApiException(
      400,
      "BAD_BOOKING_PERIOD",
      "请选择有效的开始时间与时长，单次最多连续7天"
    );
  }

  /**
   * 读取完整预约区间的底层开放时段。
   */
  List<Map<String, Object>> openRange(String device, Instant from, Instant to) {
    validatePeriod(from, to);
    var devices = db.queryForList(
      "SELECT d.id FROM gpu_device d JOIN gpu_server s ON s.namespace=d.namespace AND s.id=d.server_id WHERE d.namespace=? AND d.id=? AND d.enabled=TRUE AND s.enabled=TRUE AND (?=FALSE OR s.source='REAL')",
      ns,
      device,
      realOnly
    );
    if (devices.isEmpty()) throw new ApiException(409, "GPU_DISABLED", "该显卡当前未开放预约");
    var rows = db.queryForList(
      "SELECT * FROM gpu_slot WHERE namespace=? AND device_id=? AND start_at>=? AND start_at<? ORDER BY start_at,id",
      ns,
      device,
      ts(from),
      ts(to)
    );
    if (rows.size() != Duration.between(from, to).getSeconds() / 1800) throw new ApiException(
      409,
      "GPU_PERIOD_NOT_OPEN",
      "所选时间包含未开放的部分，请选择其他连续时间"
    );
    Instant expected = from;
    for (var row : rows) {
      if (
        !instant(row.get("start_at")).equals(expected) ||
        !instant(row.get("end_at")).equals(expected.plusSeconds(1800)) ||
        !row.get("status").equals("OPEN")
      ) throw new ApiException(
        409,
        "GPU_PERIOD_CONFLICT",
        "所选时间中有已预约或关闭的部分，整段均未预约"
      );
      expected = expected.plusSeconds(1800);
    }
    return rows;
  }

  /**
   * 构造或校验当前模块使用的键；键的格式与作用域见下面实现。
   */
  void key(String key) {
    if (key == null || !key.matches("[A-Za-z0-9_-]{8,100}")) throw new ApiException(
      400,
      "BAD_IDEMPOTENCY_KEY",
      "请提供有效的请求标识"
    );
  }

  /**
   * 受理一次业务请求；最终执行或预约确认可能在后台完成。
   */
  public Map<String, Object> submit(User user, String slot, String key, String request) {
    key(key);
    return locked(() -> {
      var existing = db.queryForList(
        "SELECT * FROM gpu_reservation WHERE namespace=? AND user_id=? AND idempotency_key=?",
        ns,
        user.id,
        key
      );
      if (!existing.isEmpty()) {
        var r = existing.get(0);
        if (
          !slot.equals(r.get("slot_id")) ||
          Duration.between(instant(r.get("start_at")), instant(r.get("end_at"))).getSeconds() !=
            1800
        ) throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "该请求标识已用于其他预约");
        return publicReservation(r);
      }
      var rows = db.queryForList("SELECT * FROM gpu_slot WHERE namespace=? AND id=?", ns, slot);
      if (rows.isEmpty()) throw new ApiException(404, "SLOT_NOT_FOUND", "时段不存在");
      var row = rows.get(0);
      return create(
        user,
        (String) row.get("device_id"),
        instant(row.get("start_at")),
        instant(row.get("end_at")),
        "",
        key,
        request
      );
    });
  }

  /**
   * 一次受理整个实验区间，任何中段冲突都不应生成部分成功的预约。
   */
  public Map<String, Object> submitRange(
    User user,
    String device,
    Instant from,
    Instant to,
    String purpose,
    String key,
    String request
  ) {
    key(key);
    validatePeriod(from, to);
    if (purpose == null) purpose = "";
    String label = purpose.trim();
    if (label.length() > 120) throw new ApiException(
      400,
      "BAD_BOOKING_PURPOSE",
      "实验名称最多120字"
    );
    return locked(() -> {
      var existing = db.queryForList(
        "SELECT r.*,s.device_id FROM gpu_reservation r JOIN gpu_slot s ON s.id=r.slot_id WHERE r.namespace=? AND r.user_id=? AND r.idempotency_key=?",
        ns,
        user.id,
        key
      );
      if (!existing.isEmpty()) {
        var r = existing.get(0);
        if (
          !Objects.equals(device, r.get("device_id")) ||
          !from.equals(instant(r.get("start_at"))) ||
          !to.equals(instant(r.get("end_at"))) ||
          !label.equals(r.get("purpose"))
        ) throw new ApiException(409, "IDEMPOTENCY_CONFLICT", "该请求标识已用于其他预约");
        return publicReservation(r);
      }
      return create(user, device, from, to, label, key, request);
    });
  }

  /**
   * 创建当前模块的记录或对象，校验与写入规则见方法体。
   */
  Map<String, Object> create(
    User user,
    String device,
    Instant from,
    Instant to,
    String purpose,
    String key,
    String request
  ) {
    if (!from.isAfter(clock.now())) throw new ApiException(
      409,
      "SLOT_UNAVAILABLE",
      "开始时间已过去，请重新选择"
    );
    var slots = openRange(device, from, to);
    String id = UUID.randomUUID().toString();
    db.update(
      "INSERT INTO gpu_reservation(id,namespace,user_id,slot_id,start_at,end_at,idempotency_key,purpose) VALUES(?,?,?,?,?,?,?,?)",
      id,
      ns,
      user.id,
      slots.get(0).get("id"),
      ts(from),
      ts(to),
      key,
      purpose
    );
    for (var slot : slots)
      db.update(
        "INSERT INTO gpu_reservation_slot(namespace,reservation_id,slot_id) VALUES(?,?,?)",
        ns,
        id,
        slot.get("id")
      );
    db.update("INSERT INTO gpu_outbox(reservation_id,namespace) VALUES(?,?)", id, ns);
    audit(user, "GPU_BOOKING_SUBMIT", request);
    return publicReservation(reservation(id));
  }

  /**
   * 在原预约上延长结束时间，冲突时保留原有预约。
   */
  public Map<String, Object> extend(
    User user,
    String id,
    Instant expectedEnd,
    Instant to,
    String request
  ) {
    var held = new ArrayList<String>();
    Map<String, Object> result;
    try {
      result = locked(() -> {
        var r = reservation(id);
        owner(user, r, false);
        Instant old = instant(r.get("end_at"));
        if (
          !r.get("status").equals("CONFIRMED") || !old.isAfter(clock.now())
        ) throw new ApiException(409, "BOOKING_NOT_ACTIVE", "只有未结束的有效预约可以续约");
        validatePeriod(instant(r.get("start_at")), to);
        if (to.equals(old)) return publicReservation(r);
        if (
          expectedEnd == null || !old.equals(expectedEnd) || !to.isAfter(old)
        ) throw new ApiException(409, "BOOKING_CHANGED", "预约时间已改变，请刷新后重新续约");
        String device = db.queryForObject(
          "SELECT device_id FROM gpu_slot WHERE id=? AND namespace=?",
          String.class,
          r.get("slot_id"),
          ns
        );
        var extra = openRange(device, old, to);
        held.addAll(footprintKeys(r, extra));
        // 事务提交前只使用短租约；即使提交结果未知，也不会产生长期虚假占用。
        if (
          !Long.valueOf(1).equals(redis.execute(holdRange, held, id, "60"))
        ) throw new ApiException(
          409,
          "EXTENSION_CONFLICT",
          "后续时间正在被其他请求预约，原预约保留"
        );
        for (var slot : extra) {
          if (
            db.update(
              "INSERT IGNORE INTO gpu_user_claim(namespace,user_id,start_at,reservation_id) VALUES(?,?,?,?)",
              ns,
              user.id,
              slot.get("start_at"),
              id
            ) != 1
          ) throw new ApiException(
            409,
            "EXTENSION_CONFLICT",
            "你在后续时间已有其他预约，原预约保留"
          );
          if (
            db.update(
              "UPDATE gpu_slot SET status='BOOKED',booking_id=? WHERE namespace=? AND id=? AND status='OPEN'",
              id,
              ns,
              slot.get("id")
            ) != 1
          ) throw new ApiException(409, "EXTENSION_CONFLICT", "续约时间已被占用，原预约保留");
          db.update(
            "INSERT INTO gpu_reservation_slot(namespace,reservation_id,slot_id) VALUES(?,?,?)",
            ns,
            id,
            slot.get("id")
          );
        }
        db.update("UPDATE gpu_reservation SET end_at=? WHERE id=?", ts(to), id);
        audit(user, "GPU_BOOKING_EXTEND", request);
        return publicReservation(reservation(id));
      });
    } catch (RuntimeException error) {
      if (!held.isEmpty()) redis.execute(release, held, id);
      throw error;
    }
    // SQL事实已经提交；镜像更新失败由后续恢复修复，不能向用户谎报续约未提交。
    try {
      locked(() -> {
        var r = reservation(id);
        if (r.get("status").equals("CONFIRMED")) mirror(r);
        return null;
      });
    } catch (RuntimeException ignored) {}
    return result;
  }

  /**
   * 取消本人有权操作的记录，运行中工作与排队记录可能采用不同路径。
   */
  public void cancel(User user, String id, boolean administration, String reason, String request) {
    if (administration) {
      admin(user);
      if (reason == null || reason.isBlank() || reason.length() > 160) throw new ApiException(
        400,
        "CANCEL_REASON_REQUIRED",
        "请填写取消原因（最多160字）"
      );
    }
    locked(() -> {
      var r = reservation(id);
      owner(user, r, administration);
      String state = (String) r.get("status");
      if (List.of("CANCELLED", "REJECTED", "COMPLETED").contains(state)) return null;
      if (
        !administration && !instant(r.get("start_at")).isAfter(clock.now())
      ) throw new ApiException(409, "BOOKING_STARTED", "预约已开始，请联系管理员处理");
      db.update(
        "UPDATE gpu_reservation SET status='CANCELLED',cancel_reason=? WHERE id=?",
        Objects.toString(reason, ""),
        id
      );
      free(r);
      audit(user, administration ? "GPU_ADMIN_CANCEL" : "GPU_BOOKING_CANCEL", request);
      return null;
    });
  }

  /**
   * 释放属于该预约的时间占用；释放时必须保持所有者对应关系。
   */
  void free(Map<String, Object> r) {
    String id = (String) r.get("id");
    db.update("DELETE FROM gpu_user_claim WHERE namespace=? AND reservation_id=?", ns, id);
    db.update(
      "UPDATE gpu_slot SET status=IF(start_at>?, 'OPEN','CLOSED'),booking_id=NULL WHERE namespace=? AND booking_id=?",
      ts(clock.now()),
      ns,
      id
    );
    var keys = footprintKeys(r, footprint(r));
    if (!keys.isEmpty()) redis.execute(release, keys, id);
  }

  /**
   * 记录预约的实际使用核验结果，计划登记不等于物理进程被强制调度。
   */
  public void usage(User user, String id, String usage, String request) {
    if (
      usage == null || !List.of("IN_USE", "USED", "CONFLICT", "NOT_USED").contains(usage)
    ) throw new ApiException(400, "BAD_USAGE", "请选择有效的使用结果");
    locked(() -> {
      var r = reservation(id);
      owner(user, r, false);
      String state = (String) r.get("status");
      if (
        !List.of("CONFIRMED", "COMPLETED").contains(state) ||
        instant(r.get("start_at")).isAfter(clock.now())
      ) throw new ApiException(409, "BOOKING_NOT_STARTED", "预约尚未开始或已取消");
      if (
        usage.equals("IN_USE") &&
        (!instant(r.get("end_at")).isAfter(clock.now()) ||
          !List.of("NOT_STARTED", "IN_USE").contains(r.get("usage_status")))
      ) throw new ApiException(409, "BAD_USAGE_TRANSITION", "该预约已结束或已记录结果");
      if (List.of("USED", "NOT_USED").contains(usage) && state.equals("CONFIRMED")) {
        db.update(
          "UPDATE gpu_reservation SET status='COMPLETED',usage_status=?,finished_at=? WHERE id=?",
          usage,
          ts(clock.now()),
          id
        );
        free(r);
      } else db.update("UPDATE gpu_reservation SET usage_status=? WHERE id=?", usage, id);
      audit(user, "GPU_USAGE_" + usage, request);
      return null;
    });
  }

  /**
   * 定时推进当前模块的维护工作；具体状态检查仍在被调用服务内完成。
   */
  public void tick() {
    // 重建发生于随后回滚的请求时，SQL Outbox 复位可能回滚而 Redis 已变更；逐条核对补发。
    locked(() -> {
      for (var row : db.queryForList(
        "SELECT o.reservation_id FROM gpu_outbox o JOIN gpu_reservation r ON r.id=o.reservation_id WHERE o.namespace=? AND o.status='SENT' AND r.status='PENDING' LIMIT 200",
        ns
      )) {
        String id = (String) row.get("reservation_id"),
          key = ns + "gpu:booking:dispatch:" + id,
          message = redis.opsForValue().get(key);
        if (
          message == null ||
          redis
            .opsForStream()
            .range(stream(), org.springframework.data.domain.Range.closed(message, message))
            .isEmpty()
        ) {
          redis.delete(key);
          db.update("UPDATE gpu_outbox SET status='PENDING' WHERE reservation_id=?", id);
        }
      }
      return null;
    });
    var ids = db.queryForList(
      "SELECT reservation_id FROM gpu_outbox WHERE namespace=? AND status='PENDING' ORDER BY created_at,reservation_id LIMIT 80",
      String.class,
      ns
    );
    for (String id : ids)
      locked(() -> {
        var r = reservation(id);
        if (!r.get("status").equals("PENDING")) {
          db.update("UPDATE gpu_outbox SET status='SENT' WHERE reservation_id=?", id);
          return null;
        }
        var slots = footprint(r);
        var keys = footprintKeys(r, slots);
        keys.add(stream());
        keys.add(ns + "gpu:booking:dispatch:" + id);
        List<?> result = redis.execute(rangeDispatch, keys, id, Integer.toString(slots.size()));
        if (result == null) throw new IllegalStateException("GPU dispatch unavailable");
        String outcome = String.valueOf(result.get(0));
        if (!outcome.equals("OK")) reject(
          r,
          outcome.equals("USER") ? "同一时间已登记其他显卡" : "该显卡时段已被其他请求占用"
        );
        db.update("UPDATE gpu_outbox SET status='SENT' WHERE reservation_id=?", id);
        return null;
      });
    for (int i = 0; i < 80; i++) {
      String message = locked(() -> {
        List<?> rows = redis.execute(receive, List.of(stream()), group(), "java-gpu");
        if (rows == null || rows.isEmpty()) return null;
        List<?> entry = (List<?>) rows.get(0);
        String msg = String.valueOf(entry.get(0));
        List<?> fields = (List<?>) entry.get(1);
        String id = String.valueOf(fields.get(1));
        confirm(id);
        return msg;
      });
      if (message == null) break;
      redis.opsForStream().acknowledge(stream(), group(), message);
      redis.opsForStream().delete(stream(), message);
    }
    locked(() -> {
      for (var r : db.queryForList(
        "SELECT * FROM gpu_reservation WHERE namespace=? AND status='CONFIRMED' AND end_at<=?",
        ns,
        ts(clock.now())
      )) {
        db.update("UPDATE gpu_reservation SET status='COMPLETED' WHERE id=?", r.get("id"));
        free(r);
      }
      return null;
    });
  }

  /**
   * 拒绝仍待处理的预约并释放对应占用。
   */
  void reject(Map<String, Object> r, String reason) {
    db.update(
      "UPDATE gpu_reservation SET status='REJECTED',reason=? WHERE id=? AND status='PENDING'",
      reason,
      r.get("id")
    );
    free(r);
  }

  /**
   * 确认待处理的业务记录；状态条件用于避免重复确认。
   */
  void confirm(String id) {
    var r = reservation(id);
    if (!r.get("status").equals("PENDING")) return;
    if (
      db.queryForObject(
        "SELECT COUNT(*) FROM app_user WHERE id=? AND status=1",
        Integer.class,
        r.get("user_id")
      ) != 1
    ) {
      reject(r, "账号已停用，预约未确认");
      return;
    }
    var slots = footprint(r);
    if (slots.isEmpty() || !instant(r.get("start_at")).isAfter(clock.now())) {
      reject(r, "开始时间已过，未能及时确认");
      return;
    }
    for (var s : slots) {
      if (
        !s.get("status").equals("OPEN") ||
        db.queryForObject(
          "SELECT COUNT(*) FROM gpu_device d JOIN gpu_server v ON v.id=d.server_id AND v.namespace=d.namespace WHERE d.id=? AND d.namespace=? AND d.enabled=TRUE AND v.enabled=TRUE AND (?=FALSE OR v.source='REAL')",
          Integer.class,
          s.get("device_id"),
          ns,
          realOnly
        ) != 1
      ) {
        reject(r, "所选时间已有冲突或被关闭，整段预约失败");
        return;
      }
    }
    for (var s : slots)
      if (
        db.update(
          "INSERT IGNORE INTO gpu_user_claim(namespace,user_id,start_at,reservation_id) VALUES(?,?,?,?)",
          ns,
          r.get("user_id"),
          s.get("start_at"),
          id
        ) != 1
      ) {
        reject(r, "同一时间已登记其他显卡，整段预约失败");
        return;
      }
    for (var s : slots)
      if (
        db.update(
          "UPDATE gpu_slot SET status='BOOKED',booking_id=? WHERE namespace=? AND id=? AND status='OPEN'",
          id,
          ns,
          s.get("id")
        ) != 1
      ) {
        reject(r, "所选时间已有冲突，整段预约失败");
        return;
      }
    db.update("UPDATE gpu_reservation SET status='CONFIRMED' WHERE id=? AND status='PENDING'", id);
    mirror(r);
  }

  /**
   * 把预约事实转成页面可用视图。
   */
  Map<String, Object> publicReservation(Map<String, Object> r) {
    var out = new LinkedHashMap<String, Object>();
    for (String key : List.of(
      "id",
      "slot_id",
      "status",
      "reason",
      "usage_status",
      "cancel_reason",
      "purpose"
    ))
      out.put(key, r.get(key));
    out.put("start_at", instant(r.get("start_at")));
    out.put("end_at", instant(r.get("end_at")));
    out.put(
      "duration_hours",
      Duration.between(instant(r.get("start_at")), instant(r.get("end_at"))).getSeconds() / 3600.0
    );
    out.put("finished_at", r.get("finished_at") == null ? null : instant(r.get("finished_at")));
    return out;
  }

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public List<Map<String, Object>> list(User user, boolean administration) {
    if (administration) admin(user);
    return db
      .queryForList(
        "SELECT r.*,d.id device_id,d.gpu_index,d.model,d.server_id,v.name server_name,v.source FROM gpu_reservation r JOIN gpu_slot s ON s.id=r.slot_id JOIN gpu_device d ON d.id=s.device_id JOIN gpu_server v ON v.namespace=d.namespace AND v.id=d.server_id WHERE r.namespace=?" +
          (administration ? "" : " AND r.user_id=?") +
          " ORDER BY r.created_at DESC,r.id DESC LIMIT 200",
        administration ? new Object[] { ns } : new Object[] { ns, user.id }
      )
      .stream()
      .map(r -> {
        var out = publicReservation(r);
        for (String key : List.of(
          "device_id",
          "gpu_index",
          "model",
          "server_id",
          "server_name",
          "source"
        ))
          out.put(key, r.get(key));
        if (administration) out.put("user_id", r.get("user_id"));
        return out;
      })
      .toList();
  }

  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  public Map<String, Object> detail(User user, String id) {
    var r = reservation(id);
    owner(user, r, false);
    return publicReservation(r);
  }
}
