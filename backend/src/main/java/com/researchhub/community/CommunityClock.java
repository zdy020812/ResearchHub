package com.researchhub.community;

import java.time.*;
import org.springframework.stereotype.Component;

/**
 * 社区统一时间入口。持久化时间用 Instant，北京时间自然日用于签到和统计；分清绝对时刻与本地日期，才能正确理解午夜边界。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
@Component
public class CommunityClock {

  /**
   * 取得当前业务时刻，便于测试替换时间来源。
   */
  public Instant now() {
    return Instant.now();
  }

  /**
   * 按业务时区取得今天的自然日。
   */
  public LocalDate today() {
    return now().atZone(ZoneId.of("Asia/Shanghai")).toLocalDate();
  }
}
