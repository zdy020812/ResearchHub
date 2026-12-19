package com.researchhub.auth;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * 登录与个人资料的 HTTP 入口。请求体 record 描述浏览器提交的数据，UserView 描述可公开返回的字段，避免返回密码摘要。Controller 负责选择登录方式，具体认证交给 AuthService。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
public class AuthController {

  private final AuthService auth;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AuthController(AuthService auth) {
    this.auth = auth;
  }

  // 仅支持邮箱；account 作为兼容别名，二者不能同时提交。
  public record AccountBody(String account, String email) {
    String identity() {
      return resolve(account, email);
    }
  }

  public record LoginBody(
    String account,
    String email,
    String code,
    String password,
    String method,
    Boolean rememberMe
  ) {
    String identity() {
      return resolve(account, email);
    }
  }

  public record ProfileBody(@NotNull @Size(max = 40) String nickname) {}

  public record PasswordBody(String currentPassword, @NotBlank String newPassword) {}

  // 用户响应视图，主动挑选字段以避免密码摘要泄露。
  public record UserView(
    Long id,
    String email,
    String nickname,
    String avatar,
    String role,
    boolean hasPassword
  ) {
    public static UserView of(User u) {
      return new UserView(
        u.id,
        u.email,
        u.nickname,
        u.avatar,
        u.role == 1 ? "ADMIN" : "USER",
        u.passwordHash != null
      );
    }
  }

  /**
   * 兼容 account/email 字段，要求只提供一种身份输入。
   */
  private static String resolve(String account, String email) {
    if ((account == null) == (email == null)) throw new ApiException(
      400,
      "BAD_ACCOUNT",
      "请提供一个邮箱地址"
    );
    return account == null ? email : account;
  }

  @GetMapping("/api/auth/csrf")
  /**
   * 为请求准备 CSRF Cookie；它用于请求校验，不代表已登录。
   */
  public Map<String, String> csrf(HttpServletRequest r, HttpServletResponse s) {
    auth.csrf(r, s);
    return Map.of("message", "请求校验已就绪");
  }

  @PostMapping("/api/auth/code")
  /**
   * 发送邮箱验证码，邮件内容和频率控制在 AuthService。
   */
  public Map<String, String> code(@RequestBody AccountBody b, HttpServletRequest r) {
    String account = b.identity();
    auth.sendCode(account, r.getRemoteAddr());
    return Map.of("message", "验证码已发送到邮箱", "channel", "EMAIL");
  }

  @PostMapping("/api/auth/login")
  /**
   * 处理验证码登录：原子消费验证码，按需创建普通用户，成功后建立会话。
   */
  public UserView login(@RequestBody LoginBody b, HttpServletRequest r, HttpServletResponse s) {
    String method = b.method == null ? "CODE" : b.method;
    if (method.equals("PASSWORD") && b.code == null && b.password != null) {
      return UserView.of(
        auth.loginPassword(
          b.identity(),
          b.password,
          r.getRemoteAddr(),
          Boolean.TRUE.equals(b.rememberMe),
          s
        )
      );
    }
    if (method.equals("CODE") && b.password == null && b.code != null) {
      return UserView.of(
        auth.login(b.identity(), b.code, r.getRemoteAddr(), Boolean.TRUE.equals(b.rememberMe), s)
      );
    }
    throw new ApiException(400, "BAD_REQUEST", "请选择密码登录或验证码登录");
  }

  @GetMapping("/api/me")
  /**
   * 返回本次请求认证用户的安全视图。
   */
  public UserView me(HttpServletRequest r) {
    return UserView.of(auth.current(r));
  }

  @PatchMapping("/api/me")
  /**
   * 取得成员展示资料或修改本人资料，接口范围由参数和调用服务决定。
   */
  public UserView profile(@Valid @RequestBody ProfileBody body, HttpServletRequest request) {
    return UserView.of(
      auth.updateNickname(
        auth.current(request),
        body.nickname(),
        String.valueOf(request.getAttribute("requestId"))
      )
    );
  }

  @PutMapping("/api/me/password")
  /**
   * 修改本人密码，当前凭据校验与会话撤销交给认证服务。
   */
  public Map<String, String> password(@Valid @RequestBody PasswordBody b, HttpServletRequest r) {
    auth.changePassword(
      auth.current(r),
      b.currentPassword,
      b.newPassword,
      String.valueOf(r.getAttribute("requestId"))
    );
    return Map.of("message", "密码已更新，请重新登录");
  }

  @PostMapping("/api/auth/logout")
  /**
   * 删除当前会话、清理浏览器 Cookie，并记录退出审计。
   */
  public Map<String, String> logout(HttpServletRequest r, HttpServletResponse s) {
    auth.logout(r, s);
    return Map.of("message", "已退出登录");
  }
}
