package com.researchhub.im;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

/** 登录用户的音视频通话与 WebRTC 信令接口。身份从现有 Cookie 取得，写操作继续经过 CSRF 校验。 */
@RestController
@RequestMapping("/api/im/calls")
public class VoiceCallController {

  private final AuthService auth;
  private final VoiceCalls calls;

  public VoiceCallController(AuthService auth, VoiceCalls calls) {
    this.auth = auth;
    this.calls = calls;
  }

  @GetMapping("/config")
  public Object config(HttpServletRequest r) {
    auth.current(r);
    return calls.iceServers();
  }

  @GetMapping("/sync")
  public Object sync(
    HttpServletRequest r,
    @RequestParam String clientId,
    @RequestParam(defaultValue = "0") long after
  ) {
    return calls.sync(auth.current(r), clientId, after);
  }

  @PostMapping("/start")
  public Object start(HttpServletRequest r, @RequestBody VoiceCalls.Start body) {
    return calls.start(auth.current(r), body);
  }

  @PostMapping("/{id}/join")
  public Object join(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody VoiceCalls.Client body
  ) {
    return calls.join(auth.current(r), id, body);
  }

  /** 群通话期间由实际接听的成员选择并邀请其他群成员。 */
  @PostMapping("/{id}/invite")
  public Object invite(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody VoiceCalls.Invite body
  ) {
    return calls.invite(auth.current(r), id, body);
  }

  @PostMapping("/{id}/leave")
  public Object leave(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody VoiceCalls.Client body
  ) {
    calls.leave(auth.current(r), id, body);
    return Map.of("ok", true);
  }

  @PostMapping("/{id}/heartbeat")
  public Object heartbeat(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody VoiceCalls.Client body
  ) {
    calls.heartbeat(auth.current(r), id, body);
    return Map.of("ok", true);
  }

  /** 摄像头与屏幕开关由已接听的浏览器上报，媒体内容仍通过 WebRTC 传输。 */
  @PostMapping("/{id}/media")
  public Object media(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody VoiceCalls.Media body
  ) {
    return calls.media(auth.current(r), id, body);
  }

  @PostMapping("/{id}/signal")
  public Object signal(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody VoiceCalls.Signal body
  ) {
    calls.signal(auth.current(r), id, body);
    return Map.of("ok", true);
  }
}
