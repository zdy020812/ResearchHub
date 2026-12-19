package com.researchhub.ai;

import com.researchhub.aitask.WorkerAccess;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * AI 资料后台清理。协调数据库中已失效数据与 Python 服务内索引存储的清理重试；使用内部服务凭据调用计算服务，和成员登录态分开。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
@ConditionalOnWebApplication
public class AiMaintenance {

  private final JdbcTemplate jdbc;
  private final String url, token;
  private final boolean enabled;
  private final com.fasterxml.jackson.databind.ObjectMapper json;
  private final HttpClient http = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(2))
    .build();

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AiMaintenance(
    JdbcTemplate jdbc,
    com.fasterxml.jackson.databind.ObjectMapper json,
    @Value("${app.ai-service-url}") String url,
    @Value("${app.ai-worker-token}") String token,
    @Value("${app.ai-maintenance-enabled:true}") boolean enabled
  ) {
    this.jdbc = jdbc;
    this.json = json;
    this.url = url;
    this.token = token;
    this.enabled = enabled;
    URI endpoint = URI.create(url);
    if (
      !java.util.Set.of("127.0.0.1", "localhost").contains(endpoint.getHost()) ||
      !endpoint.getScheme().equals("http") ||
      endpoint.getUserInfo() != null ||
      endpoint.getQuery() != null
    ) throw new IllegalArgumentException("AI 内部服务仅允许本机回环地址");
  }

  @Scheduled(fixedDelay = 15000, initialDelay = 15000)
  public void cleanup() {
    if (!enabled || token.isBlank()) return;
    for (var row : jdbc.queryForList(
      "SELECT * FROM vector_cleanup WHERE next_retry_at<=UTC_TIMESTAMP(6) ORDER BY id LIMIT 20"
    ))
      try {
        var body = json.writeValueAsString(
          Map.of("documentId", row.get("document_id"), "generation", row.get("generation"))
        );
        var request = HttpRequest.newBuilder(URI.create(url + "/cleanup"))
          .timeout(Duration.ofSeconds(4))
          .header("X-Worker-Token", token)
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(body))
          .build();
        if (
          http.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() != 200
        ) throw new IllegalStateException();
        // 延迟复扫覆盖旧解析进程迟到写入的窗口，权限/有效版本过滤在清理前已生效。
        jdbc.update(
          "DELETE FROM vector_cleanup WHERE id=? AND created_at<DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 2 MINUTE)",
          row.get("id")
        );
        jdbc.update(
          "UPDATE vector_cleanup SET next_retry_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 2 MINUTE) WHERE id=?",
          row.get("id")
        );
      } catch (Exception e) {
        jdbc.update(
          "UPDATE vector_cleanup SET next_retry_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 30 SECOND) WHERE id=?",
          row.get("id")
        );
      }
  }
}
