package com.researchhub.gpu;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.*;
import java.util.*;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;

/**
 * GPU 资源、时段与预约的 HTTP 入口。成员查看观测和预约，管理员登记资源、发布时段及切换模拟场景。实时观测和预约计划是两类数据，登记成功不表示物理进程被系统强制调度。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
public class GpuController {

  final GpuResources resources;
  final GpuBookings bookings;
  final GpuTelemetry telemetry;
  final AuthService auth;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public GpuController(
    GpuResources resources,
    GpuBookings bookings,
    GpuTelemetry telemetry,
    AuthService auth
  ) {
    this.resources = resources;
    this.bookings = bookings;
    this.telemetry = telemetry;
    this.auth = auth;
  }

  /**
   * 读取过滤器写入的请求标识，用于审计串联。
   */
  String rid(HttpServletRequest r) {
    return String.valueOf(r.getAttribute("requestId"));
  }

  public record ServerEdit(String id, String name) {}

  public record DeviceEdit(
    String serverId,
    String uuid,
    Integer index,
    String model,
    Integer memoryTotalMiB
  ) {}

  public record Enabled(boolean enabled) {}

  public record Period(Instant from, Instant to) {}

  public record Submit(String slotId, String deviceId, Instant from, Instant to, String purpose) {}

  public record Extension(Instant expectedEnd, Instant to) {}

  public record PeriodEnabled(Instant from, Instant to, boolean enabled) {}

  public record Cancel(String reason) {}

  public record Usage(String status) {}

  public record Scenario(String scenario) {}

  /**
   * 列出当前登记的服务器。
   */
  @GetMapping("/api/resources/servers")
  public List<Map<String, Object>> servers() {
    return resources.servers();
  }

  /**
   * 读取某设备在指定日期的底层时段。
   */
  @GetMapping("/api/resources/gpus/{id}/slots")
  public List<Map<String, Object>> slots(@PathVariable String id, @RequestParam LocalDate date) {
    return resources.slots(id, date);
  }

  /**
   * 管理员登记服务器。
   */
  @PostMapping("/api/admin/gpu-servers")
  public Map<String, Boolean> server(HttpServletRequest r, @RequestBody ServerEdit e) {
    resources.createServer(auth.admin(r), e.id(), e.name(), rid(r));
    return Map.of("ok", true);
  }

  /**
   * 读取或登记显卡设备，具体操作由路由和参数区分。
   */
  @PostMapping("/api/admin/gpus")
  public Map<String, String> device(HttpServletRequest r, @RequestBody DeviceEdit e) {
    return Map.of(
      "id",
      resources.createDevice(
        auth.admin(r),
        e.serverId(),
        e.uuid(),
        e.index(),
        e.model(),
        e.memoryTotalMiB(),
        rid(r)
      )
    );
  }

  /**
   * 修改设备启用状态。
   */
  @PostMapping("/api/admin/gpus/{id}/enabled")
  public Map<String, Boolean> enable(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Enabled e
  ) {
    resources.deviceEnabled(auth.admin(r), id, e.enabled(), rid(r));
    return Map.of("ok", true);
  }

  /**
   * 发布当前模块的待发工作或开放资源时段，具体对象见参数与方法体。
   */
  @PostMapping("/api/admin/gpus/{id}/slots")
  public Map<String, Integer> publish(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Period p
  ) {
    return Map.of("created", resources.publish(auth.admin(r), id, p.from(), p.to(), rid(r)));
  }

  /**
   * 修改某个底层时段的开放状态。
   */
  @PostMapping("/api/admin/gpu-slots/{id}/enabled")
  public Map<String, Boolean> slot(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Enabled e
  ) {
    resources.toggleSlot(auth.admin(r), id, e.enabled(), rid(r));
    return Map.of("ok", true);
  }

  /**
   * 管理员切换模拟采集场景，递增代次以区分迟到样本。
   */
  @PostMapping("/api/admin/gpu-scenario")
  public Map<String, Boolean> scenario(HttpServletRequest r, @RequestBody Scenario e) {
    resources.scenario(auth.admin(r), e.scenario(), rid(r));
    return Map.of("ok", true);
  }

  /**
   * 受理一次业务请求；最终执行或预约确认可能在后台完成。
   */
  @PostMapping("/api/reservations")
  public ResponseEntity<?> submit(
    HttpServletRequest r,
    @RequestBody Submit body,
    @RequestHeader(value = "Idempotency-Key", required = false) String key
  ) {
    if (body.slotId() != null) {
      if (
        body.deviceId() != null || body.from() != null || body.to() != null
      ) throw new com.researchhub.common.ApiException(400, "BAD_REQUEST", "预约参数不能混用");
      return ResponseEntity.status(202).body(
        bookings.submit(auth.current(r), body.slotId(), key, rid(r))
      );
    }
    return ResponseEntity.status(202).body(
      bookings.submitRange(
        auth.current(r),
        body.deviceId(),
        body.from(),
        body.to(),
        body.purpose(),
        key,
        rid(r)
      )
    );
  }

  /**
   * 组合连续可预约区间和占用情况，供实验预约表单展示。
   */
  @GetMapping("/api/resources/gpus/{id}/availability")
  public Map<String, Object> availability(HttpServletRequest r, @PathVariable String id) {
    return resources.availability(auth.current(r), id);
  }

  /**
   * 批量开放或关闭指定区间的底层时段。
   */
  @PostMapping("/api/admin/gpus/{id}/period-enabled")
  public Map<String, Integer> periodEnabled(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody PeriodEnabled p
  ) {
    return Map.of(
      "updated",
      resources.periodEnabled(auth.admin(r), id, p.from(), p.to(), p.enabled(), rid(r))
    );
  }

  /**
   * 在原预约上延长结束时间，冲突时保留原有预约。
   */
  @PostMapping("/api/reservations/{id}/extend")
  public Map<String, Object> extend(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Extension e
  ) {
    return bookings.extend(auth.current(r), id, e.expectedEnd(), e.to(), rid(r));
  }

  /**
   * 读取当前成员本人名下的记录，身份来自服务端认证。
   */
  @GetMapping("/api/reservations")
  public List<Map<String, Object>> mine(HttpServletRequest r) {
    return bookings.list(auth.current(r), false);
  }

  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  @GetMapping("/api/reservations/{id}")
  public Map<String, Object> detail(HttpServletRequest r, @PathVariable String id) {
    return bookings.detail(auth.current(r), id);
  }

  /**
   * 取消本人有权操作的记录，运行中工作与排队记录可能采用不同路径。
   */
  @PostMapping("/api/reservations/{id}/cancel")
  public Map<String, Boolean> cancel(HttpServletRequest r, @PathVariable String id) {
    bookings.cancel(auth.current(r), id, false, "", rid(r));
    return Map.of("ok", true);
  }

  /**
   * 记录预约的实际使用核验结果，计划登记不等于物理进程被强制调度。
   */
  @PostMapping("/api/reservations/{id}/usage")
  public Map<String, Boolean> usage(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Usage e
  ) {
    bookings.usage(auth.current(r), id, e.status(), rid(r));
    return Map.of("ok", true);
  }

  /**
   * 管理员查询当前模块的管理列表。
   */
  @GetMapping("/api/admin/reservations")
  public List<Map<String, Object>> all(HttpServletRequest r) {
    return bookings.list(auth.admin(r), true);
  }

  /**
   * 管理员执行运维取消，不能以此扩大私人正文的读取权限。
   */
  @PostMapping("/api/admin/reservations/{id}/cancel")
  public Map<String, Boolean> adminCancel(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Cancel e
  ) {
    bookings.cancel(auth.admin(r), id, true, e.reason(), rid(r));
    return Map.of("ok", true);
  }

  /**
   * 提供模拟采集进程需要的场景和代次参数。
   */
  @GetMapping("/internal/gpu/mock-config")
  public List<Map<String, Object>> mockConfig(HttpServletRequest r) {
    telemetry.authorize(r, new byte[0], true);
    return resources
      .servers()
      .stream()
      .filter(s -> s.get("source").equals("MOCK"))
      .toList();
  }
}
