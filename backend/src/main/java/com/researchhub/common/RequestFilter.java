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

@Component
public class RequestFilter extends OncePerRequestFilter {
  private final Set<String> allowedOrigins;
  private final ObjectMapper json;

  public RequestFilter(@Value("${app.allowed-origins}") String origins, ObjectMapper json) {
    allowedOrigins =
        Arrays.stream(origins.split(",")).map(String::trim).collect(Collectors.toSet());
    this.json = json;
  }

  @Override
  protected void doFilterInternal(
      HttpServletRequest request, HttpServletResponse response, FilterChain chain)
      throws ServletException, IOException {
    String requestId = UUID.randomUUID().toString();
    request.setAttribute("requestId", requestId);
    response.setHeader("X-Request-Id", requestId);
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("X-Content-Type-Options", "nosniff");
    if (request.getRequestURI().startsWith("/api/")
        && !Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod())) {
      // 使用显式 Origin 白名单，不能信任客户端传入的 X-Forwarded-Host。
      String origin = request.getHeader("Origin");
      String csrf = request.getHeader("X-CSRF-Token");
      String cookie = AuthService.cookieValue(request, "rh_csrf");
      if (!allowedOrigins.contains(origin == null ? "" : origin)
          || csrf == null
          || cookie == null
          || !MessageDigest.isEqual(
              csrf.getBytes(StandardCharsets.UTF_8), cookie.getBytes(StandardCharsets.UTF_8))) {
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
                Map.of()));
        return;
      }
    }
    chain.doFilter(request, response);
  }
}
