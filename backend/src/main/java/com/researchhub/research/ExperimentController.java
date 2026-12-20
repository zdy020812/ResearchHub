package com.researchhub.research;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

/** 实验接口只从认证会话取得成员身份，管理员也不能读取其他成员的私人实验。 */
@RestController
@RequestMapping("/api/experiments")
public class ExperimentController {

  private final ExperimentService service;
  private final AuthService auth;

  public ExperimentController(ExperimentService service, AuthService auth) {
    this.service = service;
    this.auth = auth;
  }

  @GetMapping
  public Object list(HttpServletRequest r) {
    return service.list(auth.current(r));
  }

  @PostMapping
  public Object create(
    HttpServletRequest r,
    @RequestBody ExperimentService.Draft body,
    @RequestHeader("Idempotency-Key") String key
  ) {
    return service.create(auth.current(r), body, key);
  }

  @PostMapping("/preview")
  public Object preview(HttpServletRequest r, @RequestBody ExperimentService.Draft body) {
    return service.preview(auth.current(r), body);
  }

  @GetMapping("/{id}")
  public Object detail(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestParam(required = false) Long revision
  ) {
    return service.detail(auth.current(r), id, revision);
  }

  @GetMapping("/{id}/history")
  public Object history(HttpServletRequest r, @PathVariable String id) {
    return service.history(auth.current(r), id);
  }

  @PutMapping("/{id}")
  public Object edit(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody ExperimentService.Edit body
  ) {
    return service.edit(auth.current(r), id, body);
  }

  @PostMapping("/{id}/metrics/preview")
  public Object previewMetrics(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody ExperimentService.ImportMetrics body
  ) {
    return service.previewMetrics(auth.current(r), id, body);
  }

  @PostMapping("/{id}/metrics")
  public Object metrics(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody ExperimentService.ImportMetrics body
  ) {
    return service.append(auth.current(r), id, body);
  }

  @DeleteMapping("/{id}")
  public Object remove(HttpServletRequest r, @PathVariable String id, @RequestParam long revision) {
    service.delete(auth.current(r), id, revision);
    return Map.of("ok", true);
  }

  public record Compare(List<String> ids) {}

  @PostMapping("/compare")
  public Object compare(HttpServletRequest r, @RequestBody Compare body) {
    return service.compare(auth.current(r), body.ids());
  }
}
