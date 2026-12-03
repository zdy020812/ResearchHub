package com.researchhub.config;

import org.springframework.boot.autoconfigure.flyway.FlywayConfigurationCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

@Configuration
public class IsolationConfig {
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
