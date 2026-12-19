package com.researchhub.aitask;

import java.time.*;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 后台任务配置集中入口。读取时区、额度、并发、租约和重试等参数并校验范围，避免零散的硬编码控制调度。Java 配置值来自 application.yml 与环境变量映射。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class TaskSettings {

  public final int dailyLimit, globalConcurrency, userConcurrency, leaseSeconds, maxAttempts;
  public final int retrySeconds, slotWaitSeconds;
  public final int dailyChatLimit;
  public final boolean maintenance;
  public final ZoneId zone;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskSettings(Environment env) {
    dailyChatLimit = number(env, "daily-chat-limit", 100, 1, 1000);
    dailyLimit = number(env, "daily-task-limit", 20, 1, 1000);
    globalConcurrency = number(env, "global-concurrency", 4, 1, 100);
    userConcurrency = number(env, "user-concurrency", 2, 1, 100);
    leaseSeconds = number(env, "lease-seconds", 12, 3, 120);
    maxAttempts = number(env, "max-attempts", 3, 1, 10);
    retrySeconds = number(env, "retry-seconds", 2, 1, 60);
    slotWaitSeconds = number(env, "slot-wait-seconds", 2, 1, 30);
    zone = ZoneId.of(env.getProperty("app.ai-timezone", "Asia/Shanghai"));
    maintenance =
      env.getProperty("app.ai-maintenance-enabled", Boolean.class, true) &&
      env.getProperty("spring.task.scheduling.enabled", Boolean.class, true);
  }

  /**
   * 按当前协议把数值转换为所需整数类型，避免直接混用通用 Object。
   */
  private int number(Environment env, String name, int fallback, int min, int max) {
    int value = env.getProperty("app.ai-" + name, Integer.class, fallback);
    if (value < min || value > max) throw new IllegalArgumentException(
      "Invalid AI setting: " + name
    );
    return value;
  }
}
