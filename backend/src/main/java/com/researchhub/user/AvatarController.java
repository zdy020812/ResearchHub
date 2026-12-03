package com.researchhub.user;

import com.researchhub.auth.AuthController.UserView;
import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
public class AvatarController {
  private final AvatarService avatars;
  private final AuthService auth;

  public AvatarController(AvatarService avatars, AuthService auth) {
    this.avatars = avatars;
    this.auth = auth;
  }

  @PostMapping(value = "/api/me/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public UserView upload(@RequestPart("file") MultipartFile file, HttpServletRequest request) {
    return UserView.of(
        avatars.upload(
            auth.current(request), file, String.valueOf(request.getAttribute("requestId"))));
  }

  @DeleteMapping("/api/me/avatar")
  public UserView remove(HttpServletRequest request) {
    return UserView.of(
        avatars.remove(auth.current(request), String.valueOf(request.getAttribute("requestId"))));
  }

  @GetMapping("/api/avatars/{key}")
  public ResponseEntity<Resource> image(@PathVariable String key) {
    return ResponseEntity.ok()
        .contentType(MediaType.IMAGE_PNG)
        .cacheControl(CacheControl.noStore())
        .body(avatars.image(key));
  }
}
