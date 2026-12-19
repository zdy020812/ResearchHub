package com.researchhub.aitask;

import com.researchhub.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 内部 Worker 身份校验。与浏览器会话分离，使用服务端配置的服务凭据，检查是否启用并校验请求头。不要把内部接口地址存在视为已授权。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class WorkerAccess {

  private final String token;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public WorkerAccess(@Value("${app.ai-worker-token:}") String token) {
    this.token = token;
  }

  /**
   * 检查服务凭据是否满足启用要求。
   */
  public void configured() {
    if (token.length() < 32 || token.startsWith("replace-")) throw new ApiException(
      503,
      "WORKER_NOT_CONFIGURED",
      "模拟执行服务尚未配置，请按启动说明配置 Worker"
    );
  }

  /**
   * 判断当前服务能力是否开启。
   */
  public boolean enabled() {
    return token.length() >= 32 && !token.startsWith("replace-");
  }

  /**
   * 验证内部请求是否携带有效的 Worker 服务凭据。
   */
  public void require(HttpServletRequest request) {
    configured();
    String presented = request.getHeader("X-Worker-Token");
    // 服务凭据独立于用户 Cookie，仅保护 Worker 的三个受限回调，不新增用户角色。
    if (
      presented == null ||
      !MessageDigest.isEqual(
        token.getBytes(StandardCharsets.UTF_8),
        presented.getBytes(StandardCharsets.UTF_8)
      )
    ) throw new ApiException(401, "WORKER_UNAUTHORIZED", "服务凭据无效");
  }
}
