package com.researchhub.gpu;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * GPU 预约与历史数据的后台维护。定时推进待确认预约和过期处理，并清理历史采样；开关由配置控制，实际状态变更仍在业务服务中校验。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
@ConditionalOnWebApplication
public class GpuMaintenance {

  private final GpuBookings bookings;
  private final boolean enabled;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public GpuMaintenance(
    GpuBookings bookings,
    @Value("${app.gpu-maintenance-enabled:true}") boolean enabled
  ) {
    this.bookings = bookings;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelay = 1000, initialDelay = 3000)
  public void tick() {
    if (enabled) try {
      bookings.tick();
    } catch (Exception e) {
      org.slf4j.LoggerFactory.getLogger(getClass()).warn(
        "GPU reconciliation deferred type={}",
        e.getClass().getSimpleName()
      );
    }
  }

  @Scheduled(fixedDelay = 3600000, initialDelay = 60000)
  public void clean() {
    if (enabled) bookings.db.update(
      "DELETE FROM gpu_sample WHERE namespace=? AND collected_at<?",
      bookings.ns,
      bookings.ts(bookings.clock.now().minusSeconds(86400))
    );
  }
}
