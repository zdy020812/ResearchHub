package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

/**
 * 后台任务 HTTP 与 Worker 回调入口。成员接口只操作本人的任务，管理接口提供运维视图，内部回调携带执行版本/租约信息。Controller 绑定和校验请求，状态机实际在 TaskService。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
@Validated
public class TaskController {

  private final TaskService tasks;
  private final AuthService auth;
  private final TaskEvents events;
  private final TaskDiagnostics diagnostics;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskController(
    TaskService tasks,
    AuthService auth,
    TaskEvents events,
    TaskDiagnostics diagnostics
  ) {
    this.tasks = tasks;
    this.auth = auth;
    this.events = events;
    this.diagnostics = diagnostics;
  }

  /**
   * 读取本次请求标识，传递给业务审计。
   */
  String requestId(HttpServletRequest request) {
    return String.valueOf(request.getAttribute("requestId"));
  }

  @PostMapping("/api/ai/tasks")
  /**
   * 受理一次业务请求；最终执行或预约确认可能在后台完成。
   */
  public ResponseEntity<Submitted> submit(
    HttpServletRequest request,
    @RequestHeader(value = "Idempotency-Key", required = false) String key,
    @Valid @RequestBody Input input
  ) {
    Submitted result = tasks.submit(auth.current(request), key, input, requestId(request));
    return ResponseEntity.status(result.replayed() ? 200 : 202).body(result);
  }

  @GetMapping("/api/ai/tasks")
  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Page<Summary> list(
    HttpServletRequest request,
    @RequestParam(defaultValue = "") String status,
    @RequestParam(defaultValue = "1") @Min(1) int page,
    @RequestParam(defaultValue = "12") @Min(1) @Max(50) int size
  ) {
    return tasks.list(auth.current(request), status, page, size);
  }

  @GetMapping("/api/ai/tasks/{id}")
  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  public Detail detail(HttpServletRequest request, @PathVariable String id) {
    return tasks.detail(auth.current(request), id);
  }

  @PostMapping("/api/ai/tasks/{id}/cancel")
  /**
   * 取消本人有权操作的记录，运行中工作与排队记录可能采用不同路径。
   */
  public Summary cancel(HttpServletRequest request, @PathVariable String id) {
    return tasks.cancel(auth.current(request), id, requestId(request));
  }

  @PostMapping("/api/ai/tasks/{id}/retry")
  /**
   * 重试已有工作，沿用当前业务的状态与幂等规则。
   */
  public Summary retry(
    HttpServletRequest request,
    @PathVariable String id,
    @Valid @RequestBody RetryBody body
  ) {
    return tasks.retry(auth.current(request), id, body, requestId(request));
  }

  @GetMapping(value = "/api/ai/tasks/{id}/events", produces = "text/event-stream;charset=UTF-8")
  /**
   * 提供任务事件查询/订阅；根据返回类型区分事件 Key 与 HTTP 长连接。
   */
  public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.SseEmitter> events(
    HttpServletRequest request,
    @PathVariable String id,
    @RequestHeader(value = "Last-Event-ID", required = false) String last,
    @RequestParam(required = false) String after
  ) {
    var emitter = events.subscribe(
      auth.current(request),
      AuthService.hash(AuthService.cookieValue(request, "rh_session")),
      id,
      last == null ? after : last
    );
    return ResponseEntity.ok()
      .header("Cache-Control", "no-store")
      .header("X-Accel-Buffering", "no")
      .body(emitter);
  }

  @GetMapping("/api/admin/ai/runtime")
  /**
   * 管理员读取调度运行概况。
   */
  public Map<String, Object> runtime(HttpServletRequest request) {
    auth.admin(request);
    return diagnostics.snapshot();
  }

  @GetMapping("/api/admin/ai/quotas")
  /**
   * 管理员查询成员额度配置。
   */
  public Map<String, Object> quotas(
    HttpServletRequest request,
    @RequestParam(defaultValue = "") @Size(max = 100) String search,
    @RequestParam(defaultValue = "1") @Min(1) int page,
    @RequestParam(defaultValue = "20") @Min(1) @Max(50) int size
  ) {
    auth.admin(request);
    return diagnostics.users(search, page, size);
  }

  @PatchMapping("/api/admin/users/{id}/quota")
  /**
   * 查询本人额度或调整指定成员额度，身份与路由决定可操作范围。
   */
  public Quota quota(
    HttpServletRequest request,
    @PathVariable long id,
    @Valid @RequestBody QuotaBody body
  ) {
    return tasks.editQuota(auth.admin(request), id, body, requestId(request));
  }

  @GetMapping("/api/ai/quota")
  /**
   * 查询本人额度或调整指定成员额度，身份与路由决定可操作范围。
   */
  public Quota quota(HttpServletRequest request) {
    return tasks.quota(auth.current(request));
  }

  @GetMapping("/api/ai/worker-status")
  /**
   * 提供执行服务当前状态。
   */
  public Map<String, Object> worker() {
    return tasks.workerStatus();
  }

  @GetMapping("/api/admin/tasks")
  /**
   * 分页读取管理范围内的记录；管理视图与私人详情分开。
   */
  public Page<Operations> adminList(
    HttpServletRequest request,
    @RequestParam(defaultValue = "") String status,
    @RequestParam(defaultValue = "1") @Min(1) int page,
    @RequestParam(defaultValue = "12") @Min(1) @Max(50) int size
  ) {
    auth.admin(request);
    return tasks.adminList(status, page, size);
  }

  @PostMapping("/api/admin/tasks/{id}/cancel")
  /**
   * 管理员执行运维取消，不能以此扩大私人正文的读取权限。
   */
  public Operations adminCancel(HttpServletRequest request, @PathVariable String id) {
    return tasks.adminCancel(auth.admin(request), id, requestId(request));
  }

  @PostMapping("/internal/ai/tasks/{id}/start")
  /**
   * 内部 Worker 尝试领取任务，协议版本和执行身份由状态机校验。
   */
  public Claim start(
    @PathVariable String id,
    @Valid @RequestBody ClaimBody body,
    @RequestHeader(value = "X-Worker-Protocol", defaultValue = "0") int protocol
  ) {
    if (protocol != 4) throw new com.researchhub.common.ApiException(
      400,
      "WORKER_PROTOCOL_MISMATCH",
      "请升级并重启 M4 Worker"
    );
    return tasks.claim(id, body);
  }

  @PostMapping("/internal/ai/tasks/{id}/progress")
  /**
   * 接收 Worker 进度与步骤信息，保持已确认进度不倒退。
   */
  public Callback progress(@PathVariable String id, @Valid @RequestBody ProgressBody body) {
    return tasks.progress(id, body);
  }

  @PostMapping("/internal/ai/tasks/{id}/finish")
  /**
   * 处理本次执行完成结果；先校验执行身份，再保存结果与最终状态。
   */
  public Callback finish(@PathVariable String id, @Valid @RequestBody FinishBody body) {
    return tasks.finish(id, body);
  }

  @PostMapping("/internal/ai/messages/dead")
  /**
   * 持久化无法正常处理的消息信息，便于后续排查。
   */
  public Map<String, Boolean> dead(@Valid @RequestBody DeadBody body) {
    tasks.dead(body);
    return Map.of("stored", true);
  }

  @GetMapping("/internal/ai/protocol")
  /**
   * 返回内部执行协议和租约参数，供 Worker 协调兼容性。
   */
  public Map<String, Object> protocol() {
    return diagnostics.protocol();
  }
}
