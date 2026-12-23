package com.researchhub.gpu;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * GPU 资源配置与可预约时间查询。管理服务器、设备、开放时段及演示场景；底层30分钟用于冲突计算，用户通过连续起止时间一次登记完整实验。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class GpuResources implements ApplicationRunner {

  public static final List<String> SCENARIOS = List.of(
    "NORMAL",
    "TRAINING",
    "CONFLICT",
    "RELEASE",
    "PARTIAL_LOSS",
    "OFFLINE",
    "STOPPED"
  );
  final GpuBookings bookings;
  final JdbcTemplate db;
  final GpuClock clock;
  final String ns;
  final boolean bootstrap, realOnly;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public GpuResources(
    GpuBookings bookings,
    JdbcTemplate db,
    GpuClock clock,
    @Value("${app.redis-prefix}") String ns,
    @Value("${app.gpu-demo-enabled:true}") boolean bootstrap,
    @Value("${app.gpu-real-only:false}") boolean realOnly
  ) {
    this.bookings = bookings;
    this.db = db;
    this.clock = clock;
    this.ns = ns;
    this.bootstrap = bootstrap;
    this.realOnly = realOnly;
  }

  /**
   * 执行启动或命令行入口；先看参数/配置开关，再看是否进入初始化分支。
   */
  @Override
  public void run(ApplicationArguments args) {
    if (
      bootstrap &&
      !realOnly &&
      !Arrays.stream(args.getSourceArgs()).anyMatch(
        a ->
          a.startsWith("--init-admin=") ||
          a.startsWith("--import-model=") ||
          a.equals("--check-mail")
      )
    ) seedDemo();
  }

  /**
   * 按配置初始化一台模拟服务器与五张卡，不连接真实实验室机器。
   */
  public void seedDemo() {
    if (realOnly) return;
    bookings.locked(() -> {
      db.update(
        "INSERT IGNORE INTO gpu_server(namespace,id,name,source) VALUES(?,'demo-5090','五卡实验服务器（模拟）','MOCK')",
        ns
      );
      for (int i = 0; i < 5; i++) db.update(
        "INSERT IGNORE INTO gpu_device(id,namespace,server_id,gpu_uuid,gpu_index,model,memory_total_mib) VALUES(?,?,'demo-5090',?,?,'NVIDIA GeForce RTX 5090',32604)",
        UUID.randomUUID().toString(),
        ns,
        String.format("GPU-DEMO-5090-%08d", i),
        i
      );
      for (var d : db.queryForList(
        "SELECT id FROM gpu_device WHERE namespace=? AND server_id='demo-5090' AND enabled=TRUE",
        ns
      )) {
        Instant start = Instant.ofEpochSecond((clock.now().getEpochSecond() / 1800 + 1) * 1800);
        for (int n = 0; n < 336; n++) {
          Instant at = start.plusSeconds(n * 1800L);
          db.update(
            "INSERT IGNORE INTO gpu_slot(id,namespace,device_id,start_at,end_at) VALUES(?,?,?,?,?)",
            UUID.randomUUID().toString(),
            ns,
            d.get("id"),
            bookings.ts(at),
            bookings.ts(at.plusSeconds(1800))
          );
        }
      }
      return null;
    });
  }

  /**
   * 列出当前登记的服务器。
   */
  public List<Map<String, Object>> servers() {
    return db.query(
      "SELECT * FROM gpu_server WHERE namespace=? AND (?=FALSE OR source='REAL') ORDER BY source,id",
      (r, n) -> {
        var s = new LinkedHashMap<String, Object>();
        for (String k : List.of("id", "name", "source", "enabled", "scenario", "generation"))
          s.put(k, r.getObject(k));
        s.put("scenario_at", r.getTimestamp("scenario_at").toInstant());
        return s;
      },
      ns,
      realOnly
    );
  }

  /**
   * 管理员登记服务器资源及来源。
   */
  public void createServer(User user, String id, String name, String request) {
    bookings.admin(user);
    if (
      id == null ||
      !id.matches("[A-Za-z0-9_-]{1,80}") ||
      name == null ||
      name.isBlank() ||
      name.length() > 100
    ) throw bad();
    bookings.locked(() -> {
      if (
        db.queryForObject(
          "SELECT COUNT(*) FROM gpu_server WHERE namespace=? AND id=?",
          Integer.class,
          ns,
          id
        ) > 0
      ) throw new ApiException(409, "GPU_SERVER_EXISTS", "服务器标识已存在");
      db.update(
        "INSERT INTO gpu_server(namespace,id,name,source) VALUES(?,?,?,'REAL')",
        ns,
        id,
        name.trim()
      );
      bookings.audit(user, "GPU_SERVER_CREATE", request);
      return null;
    });
  }

  /**
   * 管理员登记服务器下的显卡。
   */
  public String createDevice(
    User user,
    String server,
    String uuid,
    Integer index,
    String model,
    Integer memory,
    String request
  ) {
    bookings.admin(user);
    if (
      server == null ||
      uuid == null ||
      !uuid.matches("GPU-[A-Za-z0-9-]{8,96}") ||
      index == null ||
      index < 0 ||
      index > 255 ||
      model == null ||
      model.isBlank() ||
      model.length() > 120 ||
      memory == null ||
      memory < 1 ||
      memory > 1048576
    ) throw bad();
    return bookings.locked(() -> {
      if (
        db
          .queryForList(
            "SELECT id FROM gpu_server WHERE namespace=? AND id=? AND source='REAL' FOR UPDATE",
            ns,
            server
          )
          .isEmpty()
      ) throw new ApiException(400, "GPU_SERVER_REQUIRED", "请先登记真实服务器");
      if (
        db.queryForObject(
          "SELECT COUNT(*) FROM gpu_device WHERE namespace=? AND server_id=? AND (gpu_uuid=? OR gpu_index=?)",
          Integer.class,
          ns,
          server,
          uuid,
          index
        ) > 0
      ) throw new ApiException(409, "GPU_DEVICE_EXISTS", "该显卡已登记");
      String id = UUID.randomUUID().toString();
      db.update(
        "INSERT INTO gpu_device(id,namespace,server_id,gpu_uuid,gpu_index,model,memory_total_mib) VALUES(?,?,?,?,?,?,?)",
        id,
        ns,
        server,
        uuid,
        index,
        model.trim(),
        memory
      );
      bookings.audit(user, "GPU_DEVICE_CREATE", request);
      return id;
    });
  }

  /**
   * 启用/停用设备，并检查已有预约等业务约束。
   */
  public void deviceEnabled(User user, String id, boolean enabled, String request) {
    bookings.admin(user);
    bookings.locked(() -> {
      device(id);
      if (
        !enabled &&
        db.queryForObject(
          "SELECT COUNT(*) FROM gpu_reservation r JOIN gpu_slot s ON s.id=r.slot_id WHERE r.namespace=? AND s.device_id=? AND r.status IN ('PENDING','CONFIRMED') AND r.end_at>?",
          Integer.class,
          ns,
          id,
          bookings.ts(clock.now())
        ) > 0
      ) throw new ApiException(409, "GPU_HAS_BOOKINGS", "请先处理有效预约，再停用显卡");
      db.update("UPDATE gpu_device SET enabled=? WHERE namespace=? AND id=?", enabled, ns, id);
      bookings.audit(user, "GPU_DEVICE_TOGGLE", request);
      return null;
    });
  }

  /**
   * 读取或登记显卡设备，具体操作由路由和参数区分。
   */
  Map<String, Object> device(String id) {
    return db
      .queryForList(
        "SELECT d.* FROM gpu_device d JOIN gpu_server s ON s.namespace=d.namespace AND s.id=d.server_id WHERE d.namespace=? AND d.id=? AND (?=FALSE OR s.source='REAL')",
        ns,
        id,
        realOnly
      )
      .stream()
      .findFirst()
      .orElseThrow(() -> new ApiException(404, "GPU_NOT_FOUND", "显卡不存在"));
  }

  /**
   * 管理员发布设备在指定区间的底层时段，时段粒度不等于用户必须逐格预约。
   */
  public int publish(User user, String device, Instant from, Instant to, String request) {
    bookings.admin(user);
    if (
      from == null ||
      to == null ||
      from.getNano() != 0 ||
      to.getNano() != 0 ||
      from.getEpochSecond() % 1800 != 0 ||
      to.getEpochSecond() % 1800 != 0 ||
      !from.isAfter(clock.now()) ||
      !to.isAfter(from) ||
      Duration.between(from, to).compareTo(Duration.ofDays(7)) > 0 ||
      Duration.between(clock.now(), to).compareTo(Duration.ofDays(30)) > 0
    ) throw new ApiException(400, "BAD_GPU_PERIOD", "请选择未来30天内的整点/半点，单次最多发布7天");
    return bookings.locked(() -> {
      var d = device(device);
      if (!Boolean.TRUE.equals(d.get("enabled"))) throw new ApiException(
        409,
        "GPU_DISABLED",
        "显卡已停用"
      );
      int count = 0;
      for (Instant at = from; at.isBefore(to); at = at.plusSeconds(1800)) count += db.update(
        "INSERT IGNORE INTO gpu_slot(id,namespace,device_id,start_at,end_at) VALUES(?,?,?,?,?)",
        UUID.randomUUID().toString(),
        ns,
        device,
        bookings.ts(at),
        bookings.ts(at.plusSeconds(1800))
      );
      bookings.audit(user, "GPU_SLOT_PUBLISH", request);
      return count;
    });
  }

  /**
   * 读取某设备在指定日期的底层时段。
   */
  public List<Map<String, Object>> slots(String device, LocalDate date) {
    device(device);
    Instant from = date.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
    return db.query(
      "SELECT id,status,start_at,end_at FROM gpu_slot WHERE namespace=? AND device_id=? AND start_at>=? AND start_at<? ORDER BY start_at",
      (r, n) ->
        Map.of(
          "id",
          r.getString("id"),
          "status",
          r.getString("status"),
          "start_at",
          r.getTimestamp("start_at").toInstant(),
          "end_at",
          r.getTimestamp("end_at").toInstant()
        ),
      ns,
      device,
      bookings.ts(from),
      bookings.ts(from.plusSeconds(86400))
    );
  }

  /**
   * 组合连续可预约区间和占用情况，供实验预约表单展示。
   */
  public Map<String, Object> availability(User user, String device) {
    var d = device(device);
    Instant from = Instant.ofEpochSecond((clock.now().getEpochSecond() / 1800 + 1) * 1800),
      to = from.plusSeconds(7 * 86400);
    var rows = db.queryForList(
      "SELECT start_at,end_at,status FROM gpu_slot WHERE namespace=? AND device_id=? AND start_at>=? AND start_at<? ORDER BY start_at",
      ns,
      device,
      bookings.ts(from),
      bookings.ts(to)
    );
    Map<Instant, String> status = new HashMap<>();
    for (var r : rows) status.put(bookings.instant(r.get("start_at")), (String) r.get("status"));
    var own = new HashSet<Instant>();
    for (var r : db.queryForList(
      "SELECT start_at FROM gpu_user_claim WHERE namespace=? AND user_id=? AND start_at>=? AND start_at<?",
      ns,
      user.id,
      bookings.ts(from),
      bookings.ts(to)
    ))
      own.add(bookings.instant(r.get("start_at")));
    boolean enabled =
      Boolean.TRUE.equals(d.get("enabled")) &&
      db.queryForObject(
        "SELECT enabled FROM gpu_server WHERE namespace=? AND id=?",
        Boolean.class,
        ns,
        d.get("server_id")
      );
    var windows = new ArrayList<Map<String, Object>>();
    String last = null;
    Instant begin = from;
    for (Instant at = from; at.isBefore(to); at = at.plusSeconds(1800)) {
      String current = enabled ? status.getOrDefault(at, "UNPUBLISHED") : "CLOSED";
      if (current.equals("OPEN") && own.contains(at)) current = "USER_BOOKED";
      if (last != null && !last.equals(current)) {
        windows.add(Map.of("start_at", begin, "end_at", at, "status", last));
        begin = at;
      }
      last = current;
    }
    windows.add(Map.of("start_at", begin, "end_at", to, "status", last));
    return Map.of(
      "device_id",
      device,
      "server_now",
      clock.now(),
      "from",
      from,
      "to",
      to,
      "windows",
      windows
    );
  }

  /**
   * 批量开放或关闭指定区间的底层时段。
   */
  public int periodEnabled(
    User user,
    String device,
    Instant from,
    Instant to,
    boolean open,
    String request
  ) {
    bookings.admin(user);
    bookings.validatePeriod(from, to);
    if (!from.isAfter(clock.now())) throw new ApiException(
      400,
      "BAD_GPU_PERIOD",
      "只能调整未来的开放时间"
    );
    return bookings.locked(() -> {
      device(device);
      if (
        db.queryForObject(
          "SELECT COUNT(*) FROM gpu_slot WHERE namespace=? AND device_id=? AND start_at>=? AND start_at<? AND status='BOOKED'",
          Integer.class,
          ns,
          device,
          bookings.ts(from),
          bookings.ts(to)
        ) > 0
      ) throw new ApiException(
        409,
        "GPU_PERIOD_BOOKED",
        "这段时间包含有效预约，请先处理预约再调整开放时间"
      );
      int count = db.update(
        "UPDATE gpu_slot SET status=? WHERE namespace=? AND device_id=? AND start_at>=? AND start_at<?",
        open ? "OPEN" : "CLOSED",
        ns,
        device,
        bookings.ts(from),
        bookings.ts(to)
      );
      bookings.audit(user, "GPU_PERIOD_TOGGLE", request);
      return count;
    });
  }

  /**
   * 管理员切换一个底层时段是否开放，保护已关联预约的规则。
   */
  public void toggleSlot(User user, String slot, boolean open, String request) {
    bookings.admin(user);
    bookings.locked(() -> {
      var rows = db.queryForList("SELECT * FROM gpu_slot WHERE namespace=? AND id=?", ns, slot);
      if (rows.isEmpty()) throw new ApiException(404, "SLOT_NOT_FOUND", "时段不存在");
      var s = rows.get(0);
      device((String) s.get("device_id"));
      if (s.get("status").equals("BOOKED")) throw new ApiException(
        409,
        "SLOT_BOOKED",
        "请先取消该时段的预约"
      );
      if (!bookings.instant(s.get("start_at")).isAfter(clock.now())) throw new ApiException(
        409,
        "SLOT_PAST",
        "过去或已开始的时段不可重新开放"
      );
      db.update(
        "UPDATE gpu_slot SET status=? WHERE namespace=? AND id=?",
        open ? "OPEN" : "CLOSED",
        ns,
        slot
      );
      bookings.audit(user, "GPU_SLOT_TOGGLE", request);
      return null;
    });
  }

  /**
   * 管理员切换模拟采集场景，递增代次以区分迟到样本。
   */
  public void scenario(User user, String value, String request) {
    bookings.admin(user);
    if (realOnly) throw new ApiException(403, "GPU_DEMO_DISABLED", "已启用真实 GPU 模式");
    if (value == null || !SCENARIOS.contains(value)) throw bad();
    bookings.locked(() -> {
      db.update(
        "UPDATE gpu_server SET scenario=?,generation=generation+1,scenario_at=? WHERE namespace=? AND id='demo-5090' AND source='MOCK'",
        value,
        bookings.ts(clock.now()),
        ns
      );
      bookings.audit(user, "GPU_MOCK_SCENARIO", request);
      return null;
    });
  }

  /**
   * 构造参数错误，交给统一异常处理器转换为 HTTP 响应。
   */
  private ApiException bad() {
    return new ApiException(400, "BAD_GPU_CONFIG", "请填写有效的设备配置");
  }
}
