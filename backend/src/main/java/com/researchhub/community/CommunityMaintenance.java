package com.researchhub.community;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 社区投影修复与附件清理的定时入口。投影可以多次重建，孤立附件清理也会重新核验当前关联，避免与并发发布冲突。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
@ConditionalOnWebApplication
public class CommunityMaintenance {

  final CommunityProjection projection;
  final CommunityImages images;
  final boolean enabled;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public CommunityMaintenance(
    CommunityProjection projection,
    CommunityImages images,
    @Value("${app.community-maintenance-enabled:true}") boolean enabled
  ) {
    this.projection = projection;
    this.images = images;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelay = 2000, initialDelay = 5000)
  /**
   * 重建/补齐持久化待处理的社区 Redis 投影。
   */
  public void reconcile() {
    if (enabled) try {
      projection.reconcile();
    } catch (Exception e) {
      org.slf4j.LoggerFactory.getLogger(getClass()).warn(
        "Community projection deferred type={}",
        e.getClass().getSimpleName()
      );
    }
  }

  @Scheduled(fixedDelay = 3600000, initialDelay = 120000)
  /**
   * 清理失效/孤立的数据或文件；按当前状态再次检查，允许后台重复尝试。
   */
  public void cleanup() {
    if (enabled) images.cleanup();
  }
}
