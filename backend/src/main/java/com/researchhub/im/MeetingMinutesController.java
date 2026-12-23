package com.researchhub.im;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** 会议纪要使用现有登录会话及 CSRF 保护，所有权限由服务层再次核验。 */
@RestController
@RequestMapping("/api/im/calls/{id}/minutes")
public class MeetingMinutesController {

  private final AuthService auth;
  private final MeetingMinutes minutes;

  public MeetingMinutesController(AuthService auth, MeetingMinutes minutes) {
    this.auth = auth;
    this.minutes = minutes;
  }

  @GetMapping
  public Object detail(HttpServletRequest request, @PathVariable long id) {
    return minutes.detail(auth.current(request), id);
  }

  @PostMapping("/control")
  public Object control(
    HttpServletRequest request,
    @PathVariable long id,
    @RequestBody MeetingMinutes.Control body
  ) {
    return minutes.control(auth.current(request), id, body);
  }

  @PostMapping("/consent")
  public Object consent(
    HttpServletRequest request,
    @PathVariable long id,
    @RequestBody MeetingMinutes.Consent body
  ) {
    return minutes.consent(auth.current(request), id, body);
  }

  @PostMapping("/audio")
  public Object audio(
    HttpServletRequest request,
    @PathVariable long id,
    @RequestParam long segmentId,
    @RequestParam String clientId,
    @RequestParam String chunkKey,
    @RequestParam long startedMs,
    @RequestParam long endedMs,
    @RequestPart MultipartFile file
  ) {
    return minutes.audio(
      auth.current(request),
      id,
      segmentId,
      clientId,
      chunkKey,
      startedMs,
      endedMs,
      file
    );
  }

  @PostMapping("/retry")
  public Object retry(HttpServletRequest request, @PathVariable long id) {
    return minutes.retry(auth.current(request), id);
  }
}
