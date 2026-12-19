package com.researchhub.gpu;

import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

/**
 * 采集器上报与指标查询入口。真实上报和模拟上报使用各自校验路径，body 原始字节参与请求验证；这里接收数据，不会通过 SSH 主动连接校园服务器。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
public class GpuTelemetryController {

  private final GpuTelemetry telemetry;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public GpuTelemetryController(GpuTelemetry telemetry) {
    this.telemetry = telemetry;
  }

  /**
   * 处理 multipart 上传，校验文件并把业务记录与存储结果关联。
   */
  @PostMapping("/internal/gpu/telemetry")
  public Map<String, Boolean> upload(HttpServletRequest request, @RequestBody byte[] body) {
    telemetry.accept(request, body, false);
    return Map.of("ok", true);
  }

  /**
   * 接收模拟采集样本，使用模拟数据的校验与来源路径。
   */
  @PostMapping("/internal/gpu/mock-telemetry")
  public Map<String, Boolean> mock(HttpServletRequest request, @RequestBody byte[] body) {
    telemetry.accept(request, body, true);
    return Map.of("ok", true);
  }

  /**
   * 读取历史记录；结果范围与排序由下方条件和数量限制决定。
   */
  @GetMapping("/api/resources/gpus/{id}/history")
  public List<Map<String, Object>> history(@PathVariable String id) {
    return telemetry.history(id, 120);
  }

  /**
   * 读取各显卡最新观测，结合时间判断数据是否过期。
   */
  @GetMapping("/api/resources/gpus")
  public List<Map<String, Object>> latest() {
    return telemetry.latest();
  }
}
