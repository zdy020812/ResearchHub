package com.researchhub.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.auth.AuthService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 请求进入 MVC 前的过滤器。创建 requestId、设置响应头，并对写入类 API 请求检查 Origin 白名单和 CSRF 的 Cookie/请求头配对。认证后还会检查令牌是否属于当前会话，因此只知道一个 Cookie 值并不足以代表已登录。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class RequestFilter extends OncePerRequestFilter {

  private final Set<String> allowedOrigins;
  private final ObjectMapper json;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public RequestFilter(@Value("${app.allowed-origins}") String origins, ObjectMapper json) {
    allowedOrigins = Arrays.stream(origins.split(","))
      .map(String::trim)
      .collect(Collectors.toSet());
    this.json = json;
  }

  /**
   * 处理一次请求的入口安全检查，并生成用于定位问题的 requestId。
   */
  @Override
  protected void doFilterInternal(
    HttpServletRequest request,
    HttpServletResponse response,
    FilterChain chain
  ) throws ServletException, IOException {
    String requestId = UUID.randomUUID().toString();
    request.setAttribute("requestId", requestId);
    response.setHeader("X-Request-Id", requestId);
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("X-Content-Type-Options", "nosniff");
    if (
      request.getRequestURI().startsWith("/api/") &&
      !Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod())
    ) {
      // 使用显式 Origin 白名单，不能信任客户端传入的 X-Forwarded-Host。
      String origin = request.getHeader("Origin");
      String csrf = request.getHeader("X-CSRF-Token");
      String cookie = AuthService.cookieValue(request, "rh_csrf");
      if (
        !allowedOrigins.contains(origin == null ? "" : origin) ||
        csrf == null ||
        cookie == null ||
        !MessageDigest.isEqual(
          csrf.getBytes(StandardCharsets.UTF_8),
          cookie.getBytes(StandardCharsets.UTF_8)
        )
      ) {
        response.setStatus(403);
        response.setContentType("application/json;charset=UTF-8");
        json.writeValue(
          response.getWriter(),
          Map.of(
            "code",
            "CSRF_INVALID",
            "message",
            "请求校验失败，请刷新后重试",
            "requestId",
            requestId,
            "data",
            Map.of()
          )
        );
        return;
      }
    }
    chain.doFilter(request, response);
  }
}
