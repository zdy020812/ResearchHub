package com.researchhub.aitask;

import com.researchhub.common.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class WorkerAccess {
  private final String token;

  public WorkerAccess(@Value("${app.ai-worker-token:}") String token) {
    this.token = token;
  }

  public void configured() {
    if (token.length() < 32 || token.startsWith("replace-"))
      throw new ApiException(503, "WORKER_NOT_CONFIGURED", "模拟执行服务尚未配置，请按启动说明配置 Worker");
  }
  public boolean enabled(){return token.length()>=32&&!token.startsWith("replace-");}

  public void require(HttpServletRequest request) {
    configured();
    String presented = request.getHeader("X-Worker-Token");
    // 服务凭据独立于用户 Cookie，仅保护 Worker 的三个受限回调，不新增用户角色。
    if (presented == null
        || !MessageDigest.isEqual(
            token.getBytes(StandardCharsets.UTF_8), presented.getBytes(StandardCharsets.UTF_8)))
      throw new ApiException(401, "WORKER_UNAUTHORIZED", "服务凭据无效");
  }
}
