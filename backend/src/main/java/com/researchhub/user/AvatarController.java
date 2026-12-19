package com.researchhub.user;

import com.researchhub.auth.AuthController.UserView;
import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * 头像上传、更换和读取的 HTTP 入口。上传请求先取得当前用户，文件处理交给 AvatarService；头像读取的可见规则由服务层校验，不以文件地址难猜作为授权依据。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
public class AvatarController {

  private final AvatarService avatars;
  private final AuthService auth;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AvatarController(AvatarService avatars, AuthService auth) {
    this.avatars = avatars;
    this.auth = auth;
  }

  @PostMapping(value = "/api/me/avatar", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  /**
   * 处理 multipart 上传，校验文件并把业务记录与存储结果关联。
   */
  public UserView upload(@RequestPart("file") MultipartFile file, HttpServletRequest request) {
    return UserView.of(
      avatars.upload(auth.current(request), file, String.valueOf(request.getAttribute("requestId")))
    );
  }

  @DeleteMapping("/api/me/avatar")
  /**
   * 移除当前用户的头像关联，完成后清理不再使用的文件。
   */
  public UserView remove(HttpServletRequest request) {
    return UserView.of(
      avatars.remove(auth.current(request), String.valueOf(request.getAttribute("requestId")))
    );
  }

  @GetMapping("/api/avatars/{key}")
  /**
   * 读取头像/社区图片资源，实际可见性由对应服务规则校验。
   */
  public ResponseEntity<Resource> image(@PathVariable String key) {
    return ResponseEntity.ok()
      .contentType(MediaType.IMAGE_PNG)
      .cacheControl(CacheControl.noStore())
      .body(avatars.image(key));
  }
}
