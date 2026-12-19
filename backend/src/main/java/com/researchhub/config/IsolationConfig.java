package com.researchhub.config;

import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/**
 * 基础设施隔离配置。启动时检查本项目所用数据库、Redis 数据库编号和 Key 命名空间等约束；先阻止错误配置，再让业务组件开始工作。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
@Configuration
public class IsolationConfig {

  /**
   * 在 Flyway 迁移前检查数据库与 Redis 隔离配置，不符合时终止启动。
   */
  @Bean
  FlywayConfigurationCustomizer isolationGuard(Environment env) {
    // 在 Flyway 执行前校验隔离边界，误配时拒绝启动，不能回退到其他库。
    String url = env.getProperty("spring.datasource.url", "");
    if (!url.matches("jdbc:mysql://[^/]+/researchhub(?:\\?.*)?")) {
      throw new IllegalStateException("MySQL schema must be researchhub");
    }
    if (env.getProperty("spring.data.redis.database", Integer.class, -1) != 6) {
      throw new IllegalStateException("Redis database must be 6");
    }
    if (!env.getProperty("app.redis-prefix", "").startsWith("researchhub:")) {
      throw new IllegalStateException("Redis prefix must start with researchhub:");
    }
    return configuration -> {};
  }
}
