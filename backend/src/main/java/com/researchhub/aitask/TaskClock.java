package com.researchhub.aitask;

import java.time.Clock;
import org.springframework.context.annotation.*;

/**
 * 任务时钟的 Spring Bean 配置。将 Clock 作为依赖传入仓储，业务代码即可使用统一时间来源，测试也能替换时钟而无需修改操作系统时间。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
@Configuration
public class TaskClock {

  @Bean("aiTaskClock")
  /**
   * 注册统一任务 Clock，测试可替换它模拟时间边界。
   */
  Clock clock() {
    return Clock.systemUTC();
  }
}
