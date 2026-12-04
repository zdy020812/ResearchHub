package com.researchhub.config;

import com.researchhub.aitask.WorkerAccess;
import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebConfig implements WebMvcConfigurer {
  private final AuthService auth;
  private final WorkerAccess workers;

  public WebConfig(AuthService auth, WorkerAccess workers) {
    this.auth = auth;
    this.workers = workers;
  }

  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
        .addInterceptor(
            new HandlerInterceptor() {
              @Override
              public boolean preHandle(
                  HttpServletRequest request, HttpServletResponse response, Object handler) {
                if(request.getDispatcherType()==jakarta.servlet.DispatcherType.ASYNC)return true;
                auth.authenticate(request, response);
                if (request.getRequestURI().startsWith("/api/admin/")) auth.admin(request);
                return true;
              }
            })
        .addPathPatterns("/api/**")
        .excludePathPatterns("/api/auth/code", "/api/auth/login", "/api/auth/csrf");
    // 身份只放在 request attribute 中，无 ThreadLocal，因此无需线程复用清理。
    registry
        .addInterceptor(
            new HandlerInterceptor() {
              @Override
              public boolean preHandle(
                  HttpServletRequest request, HttpServletResponse response, Object handler) {
                workers.require(request);
                return true;
              }
            })
        .addPathPatterns("/internal/ai/**");
  }
}
