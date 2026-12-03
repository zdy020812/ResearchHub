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

  public TaskController(TaskService tasks, AuthService auth) {
    this.tasks = tasks;
    this.auth = auth;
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
  public Claim start(@PathVariable String id, @Valid @RequestBody ClaimBody body) {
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
}
