package com.researchhub.config;

import com.researchhub.aitask.WorkerAccess;
import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * MVC 拦截器配置。普通 API 由 AuthService 认证，管理路径再检查管理员角色；内部 AI 路径使用 WorkerAccess 的服务凭据。公开登录/验证码入口与内部工作入口的身份来源不同。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

  private final AuthService auth;
  private final WorkerAccess workers;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public WebConfig(AuthService auth, WorkerAccess workers) {
    this.auth = auth;
    this.workers = workers;
  }

  /**
   * 注册请求拦截链，配置需要认证的路径与允许匿名访问的登录入口。
   */
  @Override
  public void addInterceptors(InterceptorRegistry registry) {
    registry
      .addInterceptor(
        new HandlerInterceptor() {
          @Override
          public boolean preHandle(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler
          ) {
            if (request.getDispatcherType() == jakarta.servlet.DispatcherType.ASYNC) return true;
            auth.authenticate(request, response);
            if (request.getRequestURI().startsWith("/api/admin/")) auth.admin(request);
            return true;
          }
        }
      )
      .addPathPatterns("/api/**")
      .excludePathPatterns("/api/auth/code", "/api/auth/login", "/api/auth/csrf");
    // 身份只放在 request attribute 中，无 ThreadLocal，因此无需线程复用清理。
    registry
      .addInterceptor(
        new HandlerInterceptor() {
          @Override
          public boolean preHandle(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler
          ) {
            workers.require(request);
            return true;
          }
        }
      )
      .addPathPatterns("/internal/ai/**");
  }
}
