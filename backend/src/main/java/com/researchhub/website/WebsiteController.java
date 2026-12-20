package com.researchhub.website;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

/** 网页收藏接口，复用平台统一的会话认证及 CSRF 校验。 */
@RestController
@RequestMapping("/api/websites")
public class WebsiteController {

  private final WebsiteService websites;
  private final AuthService auth;

  public WebsiteController(WebsiteService websites, AuthService auth) {
    this.websites = websites;
    this.auth = auth;
  }

  @GetMapping
  public List<WebsiteService.Bookmark> list(HttpServletRequest request) {
    return websites.list(auth.current(request).id);
  }

  @PostMapping
  @ResponseStatus(HttpStatus.CREATED)
  public WebsiteService.Bookmark create(
    HttpServletRequest request,
    @RequestBody WebsiteService.Edit edit
  ) {
    return websites.create(auth.current(request).id, edit);
  }

  @PutMapping("/{id}")
  public WebsiteService.Bookmark update(
    HttpServletRequest request,
    @PathVariable long id,
    @RequestBody WebsiteService.Edit edit
  ) {
    return websites.update(auth.current(request).id, id, edit);
  }

  @DeleteMapping("/{id}")
  public Map<String, Boolean> delete(HttpServletRequest request, @PathVariable long id) {
    websites.delete(auth.current(request).id, id);
    return Map.of("ok", true);
  }
}
