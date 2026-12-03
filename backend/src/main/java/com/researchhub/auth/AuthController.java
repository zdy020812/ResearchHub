package com.researchhub.auth;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import jakarta.servlet.http.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
public class AuthController {
  private final AuthService auth;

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
      Boolean rememberMe) {
    String identity() {
      return resolve(account, email);
    }
  }

  public record ProfileBody(@NotNull @Size(max = 40) String nickname) {}

  public record PasswordBody(String currentPassword, @NotBlank String newPassword) {}

  public record UserView(
      Long id, String email, String nickname, String avatar, String role, boolean hasPassword) {
    public static UserView of(User u) {
      return new UserView(
          u.id,
          u.email,
          u.nickname,
          u.avatar,
          u.role == 1 ? "ADMIN" : "USER",
          u.passwordHash != null);
    }
  }

  private static String resolve(String account, String email) {
    if ((account == null) == (email == null))
      throw new ApiException(400, "BAD_ACCOUNT", "请提供一个邮箱地址");
    return account == null ? email : account;
  }

  @GetMapping("/api/auth/csrf")
  public Map<String, String> csrf(HttpServletRequest r, HttpServletResponse s) {
    auth.csrf(r, s);
    return Map.of("message", "请求校验已就绪");
  }

  @PostMapping("/api/auth/code")
  public Map<String, String> code(@RequestBody AccountBody b, HttpServletRequest r) {
    String account = b.identity();
    auth.sendCode(account, r.getRemoteAddr());
    return Map.of("message", "验证码已发送到邮箱", "channel", "EMAIL");
  }

  @PostMapping("/api/auth/login")
  public UserView login(@RequestBody LoginBody b, HttpServletRequest r, HttpServletResponse s) {
    String method = b.method == null ? "CODE" : b.method;
    if (method.equals("PASSWORD") && b.code == null && b.password != null) {
      return UserView.of(
          auth.loginPassword(
              b.identity(), b.password, r.getRemoteAddr(), Boolean.TRUE.equals(b.rememberMe), s));
    }
    if (method.equals("CODE") && b.password == null && b.code != null) {
      return UserView.of(
          auth.login(
              b.identity(), b.code, r.getRemoteAddr(), Boolean.TRUE.equals(b.rememberMe), s));
    }
    throw new ApiException(400, "BAD_REQUEST", "请选择密码登录或验证码登录");
  }

  @GetMapping("/api/me")
  public UserView me(HttpServletRequest r) {
    return UserView.of(auth.current(r));
  }

  @PatchMapping("/api/me")
  public UserView profile(@Valid @RequestBody ProfileBody body, HttpServletRequest request) {
    return UserView.of(
        auth.updateNickname(
            auth.current(request),
            body.nickname(),
            String.valueOf(request.getAttribute("requestId"))));
  }

  @PutMapping("/api/me/password")
  public Map<String, String> password(@Valid @RequestBody PasswordBody b, HttpServletRequest r) {
    auth.changePassword(
        auth.current(r),
        b.currentPassword,
        b.newPassword,
        String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "密码已更新，请重新登录");
  }

  @PostMapping("/api/auth/logout")
  public Map<String, String> logout(HttpServletRequest r, HttpServletResponse s) {
    auth.logout(r, s);
    return Map.of("message", "已退出登录");
  }
}
