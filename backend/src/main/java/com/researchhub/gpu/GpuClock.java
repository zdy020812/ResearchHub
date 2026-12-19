package com.researchhub.gpu;

import java.time.Instant;
import org.springframework.stereotype.Component;

/**
 * GPU 模块时间入口。把当前时刻封装成可替换的方法，预约和采样逻辑共用它；测试用替换时钟检查到期、跨日等边界。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
@Component
/**
 * 取得当前业务时刻，便于测试替换时间来源。
 */
public class GpuClock {

  public Instant now() {
    return Instant.now();
  }
}
