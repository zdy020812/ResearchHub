package com.researchhub.aitask;

import org.slf4j.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 任务后台维护入口。定期协调状态修复和 Outbox 发布；定时执行可能反复遇到同一条记录，因此真正的写入逻辑仍必须通过状态、事务与幂等约束保护。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
@ConditionalOnWebApplication
public class TaskMaintenance {

  private static final Logger log = LoggerFactory.getLogger(TaskMaintenance.class);
  private final TaskSettings settings;
  private final WorkerAccess access;
  private final TaskService tasks;
  private final TaskOutbox outbox;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public TaskMaintenance(
    TaskSettings settings,
    WorkerAccess access,
    TaskService tasks,
    TaskOutbox outbox
  ) {
    this.settings = settings;
    this.access = access;
    this.tasks = tasks;
    this.outbox = outbox;
  }

  @Scheduled(fixedDelayString = "${app.ai-maintenance-ms:500}", initialDelay = 2500)
  /**
   * 定时推进当前模块的维护工作；具体状态检查仍在被调用服务内完成。
   */
  public void tick() {
    if (!settings.maintenance || !access.enabled()) return;
    try {
      tasks.maintain();
      outbox.repairMissingMessages();
      outbox.publish();
    } catch (Exception e) {
      log.warn("AI reconciliation deferred reason={}", e.getClass().getSimpleName());
    }
  }
}
