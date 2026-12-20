package com.researchhub.research;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;

/** 报告生成走任务队列，编辑、确认、导出通过本人身份与版本校验。 */
@RestController
@RequestMapping("/api/reports")
public class ReportController {

  private final ReportService reports;
  private final AuthService auth;

  public ReportController(ReportService reports, AuthService auth) {
    this.reports = reports;
    this.auth = auth;
  }

  @GetMapping
  public Object list(HttpServletRequest r) {
    return reports.list(auth.current(r));
  }

  @PostMapping
  public Object generate(
    HttpServletRequest r,
    @RequestHeader("Idempotency-Key") String key,
    @RequestBody ReportService.Generate body
  ) {
    return reports.generate(
      auth.current(r),
      body,
      key,
      String.valueOf(r.getAttribute("requestId"))
    );
  }

  @GetMapping("/{id}")
  public Object detail(HttpServletRequest r, @PathVariable String id) {
    return reports.detail(auth.current(r), id);
  }

  @PutMapping("/{id}")
  public Object edit(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody ReportService.Edit body
  ) {
    return reports.edit(auth.current(r), id, body);
  }

  @PostMapping("/{id}/review")
  public Object review(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody ReportService.Review body
  ) {
    return reports.review(auth.current(r), id, body);
  }

  @GetMapping("/{id}/export")
  public Object export(HttpServletRequest r, @PathVariable String id) {
    return reports.export(auth.current(r), id);
  }
}
