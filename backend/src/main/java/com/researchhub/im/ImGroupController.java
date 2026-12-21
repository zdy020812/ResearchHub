package com.researchhub.im;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** 群聊管理 HTTP 入口。登录与 CSRF 校验复用平台已有机制，群主鉴权在服务层执行。 */
@RestController
@RequestMapping("/api/im/groups")
public class ImGroupController {

  private final AuthService auth;
  private final ImGroups groups;

  public ImGroupController(AuthService auth, ImGroups groups) {
    this.auth = auth;
    this.groups = groups;
  }

  @PostMapping
  public Object create(HttpServletRequest r, @RequestBody ImGroups.Create body) {
    return groups.create(auth.current(r), body);
  }

  @GetMapping("/{id}")
  public Object detail(HttpServletRequest r, @PathVariable long id) {
    return groups.detail(auth.current(r), id);
  }

  @PutMapping("/{id}")
  public Object edit(HttpServletRequest r, @PathVariable long id, @RequestBody ImGroups.Edit body) {
    return groups.edit(auth.current(r), id, body);
  }

  @PostMapping(value = "/{id}/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public Object avatar(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam long revision,
    @RequestPart("file") MultipartFile file
  ) {
    return groups.avatar(auth.current(r), id, revision, file);
  }

  @GetMapping("/{id}/avatar")
  public ResponseEntity<byte[]> avatar(HttpServletRequest r, @PathVariable long id) {
    return ResponseEntity.ok()
      .contentType(MediaType.IMAGE_PNG)
      .cacheControl(CacheControl.noStore())
      .header("X-Content-Type-Options", "nosniff")
      .body(groups.avatar(auth.current(r), id));
  }

  @PostMapping("/{id}/members")
  public Object invite(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody ImGroups.Invite body
  ) {
    return groups.invite(auth.current(r), id, body);
  }

  @DeleteMapping("/{id}/members/{member}")
  public Object kick(HttpServletRequest r, @PathVariable long id, @PathVariable long member) {
    return groups.kick(auth.current(r), id, member);
  }

  @PostMapping("/{id}/leave")
  public Object leave(HttpServletRequest r, @PathVariable long id) {
    groups.leave(auth.current(r), id);
    return Map.of("ok", true);
  }

  @PutMapping("/{id}/owner")
  public Object transfer(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody ImGroups.Transfer body
  ) {
    return groups.transfer(auth.current(r), id, body);
  }
}
