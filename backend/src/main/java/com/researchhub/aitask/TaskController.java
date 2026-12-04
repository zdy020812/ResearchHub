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

@RestController
@Validated
public class TaskController {
  private final TaskService tasks;
  private final AuthService auth;
  private final TaskEvents events;
  private final TaskDiagnostics diagnostics;

  public TaskController(TaskService tasks, AuthService auth,TaskEvents events,TaskDiagnostics diagnostics) {
    this.tasks = tasks;
    this.auth = auth;
    this.events=events;this.diagnostics=diagnostics;
  }

  String requestId(HttpServletRequest request) {
    return String.valueOf(request.getAttribute("requestId"));
  }

  @PostMapping("/api/ai/tasks")
  public ResponseEntity<Submitted> submit(
      HttpServletRequest request,
      @RequestHeader(value = "Idempotency-Key", required = false) String key,
      @Valid @RequestBody Input input) {
    Submitted result = tasks.submit(auth.current(request), key, input, requestId(request));
    return ResponseEntity.status(result.replayed() ? 200 : 202).body(result);
  }

  @GetMapping("/api/ai/tasks")
  public Page<Summary> list(
      HttpServletRequest request,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "12") @Min(1) @Max(50) int size) {
    return tasks.list(auth.current(request), status, page, size);
  }

  @GetMapping("/api/ai/tasks/{id}")
  public Detail detail(HttpServletRequest request, @PathVariable String id) {
    return tasks.detail(auth.current(request), id);
  }

  @PostMapping("/api/ai/tasks/{id}/cancel")
  public Summary cancel(HttpServletRequest request, @PathVariable String id) {
    return tasks.cancel(auth.current(request), id, requestId(request));
  }
  @PostMapping("/api/ai/tasks/{id}/retry")
  public Summary retry(HttpServletRequest request,@PathVariable String id,@Valid @RequestBody RetryBody body){return tasks.retry(auth.current(request),id,body,requestId(request));}
  @GetMapping(value="/api/ai/tasks/{id}/events",produces="text/event-stream;charset=UTF-8")
  public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.SseEmitter> events(HttpServletRequest request,@PathVariable String id,
      @RequestHeader(value="Last-Event-ID",required=false)String last,@RequestParam(required=false)String after){
    var emitter=events.subscribe(auth.current(request),AuthService.hash(AuthService.cookieValue(request,"rh_session")),id,last==null?after:last);
    return ResponseEntity.ok().header("Cache-Control","no-store").header("X-Accel-Buffering","no").body(emitter);
  }
  @GetMapping("/api/admin/ai/runtime")
  public Map<String,Object> runtime(HttpServletRequest request){auth.admin(request);return diagnostics.snapshot();}
  @GetMapping("/api/admin/ai/quotas")
  public Map<String,Object> quotas(HttpServletRequest request,@RequestParam(defaultValue="")@Size(max=100)String search,@RequestParam(defaultValue="1")@Min(1)int page,@RequestParam(defaultValue="20")@Min(1)@Max(50)int size){auth.admin(request);return diagnostics.users(search,page,size);}
  @PatchMapping("/api/admin/users/{id}/quota")
  public Quota quota(HttpServletRequest request,@PathVariable long id,@Valid @RequestBody QuotaBody body){return tasks.editQuota(auth.admin(request),id,body,requestId(request));}

  @GetMapping("/api/ai/quota")
  public Quota quota(HttpServletRequest request) {
    return tasks.quota(auth.current(request));
  }

  @GetMapping("/api/ai/worker-status")
  public Map<String, Object> worker() {
    return tasks.workerStatus();
  }

  @GetMapping("/api/admin/tasks")
  public Page<Operations> adminList(
      HttpServletRequest request,
      @RequestParam(defaultValue = "") String status,
      @RequestParam(defaultValue = "1") @Min(1) int page,
      @RequestParam(defaultValue = "12") @Min(1) @Max(50) int size) {
    auth.admin(request);
    return tasks.adminList(status, page, size);
  }

  @PostMapping("/api/admin/tasks/{id}/cancel")
  public Operations adminCancel(HttpServletRequest request, @PathVariable String id) {
    return tasks.adminCancel(auth.admin(request), id, requestId(request));
  }

  @PostMapping("/internal/ai/tasks/{id}/start")
  public Claim start(@PathVariable String id, @Valid @RequestBody ClaimBody body,@RequestHeader(value="X-Worker-Protocol",defaultValue="0")int protocol) {
    if(protocol!=4)throw new com.researchhub.common.ApiException(400,"WORKER_PROTOCOL_MISMATCH","请升级并重启 M4 Worker");
    return tasks.claim(id, body);
  }

  @PostMapping("/internal/ai/tasks/{id}/progress")
  public Callback progress(@PathVariable String id, @Valid @RequestBody ProgressBody body) {
    return tasks.progress(id, body);
  }

  @PostMapping("/internal/ai/tasks/{id}/finish")
  public Callback finish(@PathVariable String id, @Valid @RequestBody FinishBody body) {
    return tasks.finish(id, body);
  }
  @PostMapping("/internal/ai/messages/dead")
  public Map<String,Boolean> dead(@Valid @RequestBody DeadBody body){tasks.dead(body);return Map.of("stored",true);}
  @GetMapping("/internal/ai/protocol")
  public Map<String,Object> protocol(){return diagnostics.protocol();}
}
