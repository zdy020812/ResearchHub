package com.researchhub.config;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class IsolationConfigTest {
  MockEnvironment valid() {
    return new MockEnvironment()
        .withProperty(
            "spring.datasource.url",
            "jdbc:mysql://127.0.0.1:3306/researchhub?connectionTimeZone=UTC")
        .withProperty("spring.data.redis.database", "6")
        .withProperty("app.redis-prefix", "researchhub:");
  }

  @Test
  void acceptsProjectDatabase() {
    assertNotNull(new IsolationConfig().isolationGuard(valid()));
  }

  @Test
  void rejectsOtherMysqlSchema() {
    assertThrows(
        IllegalStateException.class,
        () ->
            new IsolationConfig()
                .isolationGuard(
                    valid().withProperty("spring.datasource.url", "jdbc:mysql://localhost/other")));
  }

  @Test
  void rejectsDbZero() {
    assertThrows(
        IllegalStateException.class,
        () ->
            new IsolationConfig()
                .isolationGuard(valid().withProperty("spring.data.redis.database", "0")));
  }

  @Test
  void rejectsForeignNamespace() {
    assertThrows(
        IllegalStateException.class,
        () ->
            new IsolationConfig()
                .isolationGuard(valid().withProperty("app.redis-prefix", "other:")));
  }
}
