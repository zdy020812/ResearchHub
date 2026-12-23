package com.researchhub.gpu;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * GPU 指标上报校验与观测查询。验证采集请求、时间和字段，把样本写入当前命名空间，再组合最新状态和历史趋势。指标有新鲜度，旧样本不能继续作为显卡当前空闲的依据。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class GpuTelemetry {

  public record Gpu(
    String uuid,
    Integer index,
    String model,
    Integer memoryTotalMiB,
    Integer memoryUsedMiB,
    Integer utilizationPercent,
    Integer temperatureC,
    Double powerW,
    Integer fanPercent
  ) {}

  public record Sample(String serverId, Instant collectedAt, List<Gpu> gpus, Long generation) {}

  private final JdbcTemplate db;
  private final StringRedisTemplate redis;
  private final TransactionTemplate tx;
  private final ObjectMapper json;
  private final GpuClock clock;
  private final String ns, realServer, realServerName;
  private final boolean realOnly, autoRegister;
  private final byte[] realToken, mockToken;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public GpuTelemetry(
    JdbcTemplate db,
    StringRedisTemplate redis,
    TransactionTemplate tx,
    ObjectMapper json,
    GpuClock clock,
    @Value("${app.redis-prefix}") String ns,
    @Value("${app.gpu-agent-token:}") String token,
    @Value("${app.gpu-mock-token:}") String mockToken,
    @Value("${app.gpu-real-server-id:lab-gpu-01}") String realServer,
    @Value("${app.gpu-real-server-name:实验室 GPU 服务器}") String realServerName,
    @Value("${app.gpu-real-only:false}") boolean realOnly,
    @Value("${app.gpu-auto-register:false}") boolean autoRegister
  ) {
    this.db = db;
    this.redis = redis;
    this.tx = tx;
    this.json = json;
    this.clock = clock;
    this.ns = ns;
    this.realServer = realServer;
    this.realServerName = realServerName;
    this.realOnly = realOnly;
    this.autoRegister = autoRegister;
    realToken = token.getBytes(StandardCharsets.UTF_8);
    this.mockToken = mockToken.getBytes(StandardCharsets.UTF_8);
  }

  /**
   * 验证采集请求的服务身份、签名与重放约束。
   */
  public void authorize(HttpServletRequest request, byte[] body, boolean mock) {
    if (mock && realOnly) throw new ApiException(403, "GPU_DEMO_DISABLED", "已启用真实 GPU 模式");
    byte[] token = mock ? mockToken : realToken;
    if (token.length < 32 || MessageDigest.isEqual(realToken, mockToken)) throw new ApiException(
      503,
      "GPU_AGENT_NOT_CONFIGURED",
      "GPU 采集服务尚未配置"
    );
    if (body.length > 16384) throw bad();
    try {
      String sent = request.getHeader("X-GPU-Sent-At"),
        nonce = request.getHeader("X-GPU-Nonce"),
        signature = request.getHeader("X-GPU-Signature");
      long epoch = Long.parseLong(sent);
      if (
        epoch < clock.now().getEpochSecond() - 120 ||
        epoch > clock.now().getEpochSecond() + 120 ||
        nonce == null ||
        !nonce.matches("[A-Za-z0-9_-]{16,80}") ||
        signature == null ||
        !signature.matches("[0-9a-f]{64}")
      ) throw new IllegalArgumentException();
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(token, "HmacSHA256"));
      mac.update((sent + "\n" + nonce + "\n").getBytes(StandardCharsets.UTF_8));
      String actual = HexFormat.of().formatHex(mac.doFinal(body));
      if (
        !MessageDigest.isEqual(
          actual.getBytes(StandardCharsets.US_ASCII),
          signature.getBytes(StandardCharsets.US_ASCII)
        )
      ) throw new IllegalArgumentException();
      if (
        !Boolean.TRUE.equals(
          redis.opsForValue().setIfAbsent(ns + "gpu:nonce:" + nonce, "1", Duration.ofMinutes(3))
        )
      ) throw new ApiException(409, "GPU_SAMPLE_REPLAY", "重复的 GPU 指标批次");
    } catch (ApiException e) {
      throw e;
    } catch (Exception e) {
      throw new ApiException(401, "GPU_AGENT_UNAUTHORIZED", "采集器认证失败");
    }
  }

  /**
   * 校验上报请求、解析采样载荷后进入持久化流程。
   */
  public void accept(HttpServletRequest request, byte[] body, boolean mock) {
    authorize(request, body, mock);
    Sample sample;
    try {
      sample = json.readValue(body, Sample.class);
    } catch (Exception e) {
      throw bad();
    }
    store(sample, mock);
  }

  /**
   * 校验后保存上传文件/采样数据，存储位置由当前模块决定。
   */
  void store(Sample s, boolean mock) {
    validate(s);
    if (mock && realOnly) throw new ApiException(403, "GPU_DEMO_DISABLED", "已启用真实 GPU 模式");
    if (!mock && !s.serverId().equals(realServer)) throw new ApiException(
      403,
      "GPU_SOURCE_MISMATCH",
      "采集器与设备来源不匹配"
    );
    tx.executeWithoutResult(status -> {
      if (!mock && autoRegister) {
        if (realServerName.isBlank() || realServerName.length() > 100) throw bad();
        db.update(
          "INSERT INTO gpu_server(namespace,id,name,source) VALUES(?,?,?,'REAL') ON DUPLICATE KEY UPDATE id=VALUES(id)",
          ns,
          s.serverId(),
          realServerName.trim()
        );
      }
      var servers = db.queryForList(
        "SELECT * FROM gpu_server WHERE namespace=? AND id=? FOR UPDATE",
        ns,
        s.serverId()
      );
      if (servers.isEmpty()) throw new ApiException(
        403,
        "GPU_SERVER_UNREGISTERED",
        "请先由管理员登记服务器与显卡"
      );
      var server = servers.get(0);
      if (
        !(mock ? "MOCK" : "REAL").equals(server.get("source")) ||
        !Boolean.TRUE.equals(server.get("enabled")) ||
        (!mock && !s.serverId().equals(realServer))
      ) throw new ApiException(403, "GPU_SOURCE_MISMATCH", "采集器与设备来源不匹配");
      if (
        mock &&
        (!Objects.equals(s.generation(), ((Number) server.get("generation")).longValue()) ||
          List.of("OFFLINE", "STOPPED").contains(server.get("scenario")))
      ) throw new ApiException(409, "GPU_SCENARIO_CHANGED", "模拟场景已改变");
      if (
        server.get("last_sample_at") != null &&
        !s.collectedAt().isAfter(GpuBookings.instant(server.get("last_sample_at")))
      ) throw new ApiException(409, "GPU_SAMPLE_STALE", "旧批次不能覆盖新采样");
      for (Gpu g : s.gpus()) {
        var devices = db.queryForList(
          "SELECT * FROM gpu_device WHERE namespace=? AND server_id=? AND gpu_uuid=?",
          ns,
          s.serverId(),
          g.uuid()
        );
        if (devices.isEmpty() && !mock && autoRegister) {
          // 服务器行锁保护并发登记。UUID 维持设备及预约身份，编号冲突需要管理员处理。
          if (
            db.queryForObject(
              "SELECT COUNT(*) FROM gpu_device WHERE namespace=? AND server_id=? AND gpu_index=?",
              Integer.class,
              ns,
              s.serverId(),
              g.index()
            ) != 0
          ) throw new ApiException(409, "GPU_DEVICE_MISMATCH", "GPU 编号已被登记，请核对 UUID");
          String id = UUID.randomUUID().toString();
          db.update(
            "INSERT INTO gpu_device(id,namespace,server_id,gpu_uuid,gpu_index,model,memory_total_mib) VALUES(?,?,?,?,?,?,?)",
            id,
            ns,
            s.serverId(),
            g.uuid(),
            g.index(),
            g.model(),
            g.memoryTotalMiB()
          );
          devices = db.queryForList("SELECT * FROM gpu_device WHERE id=?", id);
        }
        if (devices.isEmpty()) throw new ApiException(
          403,
          "GPU_DEVICE_UNREGISTERED",
          "指标包含未登记的显卡"
        );
        var d = devices.get(0);
        if (
          ((Number) d.get("gpu_index")).intValue() != g.index() ||
          ((Number) d.get("memory_total_mib")).intValue() != g.memoryTotalMiB() ||
          !d.get("model").equals(g.model())
        ) throw new ApiException(400, "GPU_DEVICE_MISMATCH", "指标与登记设备不一致");
        db.update(
          """
          INSERT INTO gpu_telemetry(namespace,server_id,gpu_uuid,gpu_index,model,memory_total_mib,memory_used_mib,utilization_percent,temperature_c,power_w,fan_percent,collected_at,received_at)
          VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE memory_used_mib=VALUES(memory_used_mib),utilization_percent=VALUES(utilization_percent),temperature_c=VALUES(temperature_c),power_w=VALUES(power_w),fan_percent=VALUES(fan_percent),collected_at=VALUES(collected_at),received_at=VALUES(received_at)
          """,
          ns,
          s.serverId(),
          g.uuid(),
          g.index(),
          g.model(),
          g.memoryTotalMiB(),
          g.memoryUsedMiB(),
          g.utilizationPercent(),
          g.temperatureC(),
          g.powerW(),
          g.fanPercent(),
          Timestamp.from(s.collectedAt()),
          Timestamp.from(clock.now())
        );
        db.update(
          "INSERT INTO gpu_sample(namespace,device_id,collected_at,memory_used_mib,utilization_percent,temperature_c,power_w,fan_percent) VALUES(?,?,?,?,?,?,?,?)",
          ns,
          d.get("id"),
          Timestamp.from(s.collectedAt()),
          g.memoryUsedMiB(),
          g.utilizationPercent(),
          g.temperatureC(),
          g.powerW(),
          g.fanPercent()
        );
      }
      db.update(
        "UPDATE gpu_server SET last_sample_at=? WHERE namespace=? AND id=?",
        Timestamp.from(s.collectedAt()),
        ns,
        s.serverId()
      );
    });
  }

  /**
   * 构造参数错误，交给统一异常处理器转换为 HTTP 响应。
   */
  private ApiException bad() {
    return new ApiException(400, "BAD_GPU_SAMPLE", "GPU 指标格式无效");
  }

  /**
   * 检查输入字段与业务边界，失败时抛出可展示的业务错误。
   */
  private void validate(Sample s) {
    if (
      s == null ||
      s.serverId() == null ||
      !s.serverId().matches("[A-Za-z0-9_-]{1,80}") ||
      s.collectedAt() == null ||
      s.gpus() == null ||
      s.gpus().isEmpty() ||
      s.gpus().size() > 16 ||
      Math.abs(Duration.between(s.collectedAt(), clock.now()).toSeconds()) > 120
    ) throw bad();
    Set<String> ids = new HashSet<>();
    Set<Integer> indices = new HashSet<>();
    for (Gpu g : s.gpus())
      if (
        g == null ||
        g.index() == null ||
        g.memoryTotalMiB() == null ||
        g.memoryUsedMiB() == null ||
        g.utilizationPercent() == null ||
        g.uuid() == null ||
        !g.uuid().matches("GPU-[A-Za-z0-9-]{8,96}") ||
        !ids.add(g.uuid()) ||
        !indices.add(g.index()) ||
        g.index() < 0 ||
        g.index() > 255 ||
        g.model() == null ||
        g.model().isBlank() ||
        g.model().length() > 120 ||
        g.memoryTotalMiB() < 1 ||
        g.memoryTotalMiB() > 1048576 ||
        g.memoryUsedMiB() < 0 ||
        g.memoryUsedMiB() > g.memoryTotalMiB() ||
        g.utilizationPercent() < 0 ||
        g.utilizationPercent() > 100 ||
        (g.temperatureC() != null && (g.temperatureC() < 0 || g.temperatureC() > 150)) ||
        (g.powerW() != null &&
          (!Double.isFinite(g.powerW()) || g.powerW() < 0 || g.powerW() > 2000)) ||
        (g.fanPercent() != null && (g.fanPercent() < 0 || g.fanPercent() > 100))
      ) throw bad();
  }

  /**
   * 读取各显卡最新观测，结合时间判断数据是否过期。
   */
  public List<Map<String, Object>> latest() {
    var rows = db.queryForList(
      "SELECT d.*,s.name server_name,s.source,s.enabled server_enabled,t.memory_used_mib,t.utilization_percent,t.temperature_c,t.power_w,t.fan_percent,t.collected_at,t.received_at FROM gpu_device d JOIN gpu_server s ON s.namespace=d.namespace AND s.id=d.server_id LEFT JOIN gpu_telemetry t ON t.namespace=d.namespace AND t.server_id=d.server_id AND t.gpu_uuid=d.gpu_uuid WHERE d.namespace=? AND (?=FALSE OR s.source='REAL') ORDER BY s.source,d.server_id,d.gpu_index",
      ns,
      realOnly
    );
    return rows
      .stream()
      .map(row -> {
        Map<String, Object> out = new LinkedHashMap<String, Object>(row);
        Instant received =
            row.get("received_at") == null ? null : GpuBookings.instant(row.get("received_at")),
          collected =
            row.get("collected_at") == null ? null : GpuBookings.instant(row.get("collected_at"));
        boolean fresh =
          received != null &&
          collected != null &&
          Duration.between(received, clock.now()).getSeconds() <= 90 &&
          Duration.between(collected, clock.now()).getSeconds() <= 90;
        out.put("fresh", fresh);
        out.put("received_at", received);
        out.put("collected_at", collected);
        out.remove("namespace");
        String observation = "UNKNOWN";
        if (fresh) {
          int mem = ((Number) row.get("memory_used_mib")).intValue(),
            util = ((Number) row.get("utilization_percent")).intValue();
          if (mem >= 1024 || util > 10) observation = "BUSY";
          else {
            var history = history((String) row.get("id"), 3);
            observation =
              history.size() == 3 &&
              history
                .stream()
                .allMatch(
                  p ->
                    ((Number) p.get("memory_used_mib")).intValue() < 512 &&
                    ((Number) p.get("utilization_percent")).intValue() <= 5
                )
                ? "LIKELY_IDLE"
                : "OBSERVING";
          }
        }
        out.put("observation", observation);
        return out;
      })
      .toList();
  }

  /**
   * 读取历史记录；结果范围与排序由下方条件和数量限制决定。
   */
  public List<Map<String, Object>> history(String device, int count) {
    return db.query(
      "SELECT * FROM gpu_sample WHERE namespace=? AND device_id=? ORDER BY collected_at DESC LIMIT ?",
      (r, n) -> {
        var p = new LinkedHashMap<String, Object>();
        p.put("at", r.getTimestamp("collected_at").toInstant());
        for (String key : List.of(
          "memory_used_mib",
          "utilization_percent",
          "temperature_c",
          "power_w",
          "fan_percent"
        ))
          p.put(key, r.getObject(key));
        return p;
      },
      ns,
      device,
      count
    );
  }
}
