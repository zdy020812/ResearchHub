package com.researchhub.document;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 文档后台清理/重试任务。处理数据库记录的缓存失效与文件清理工作，使请求期间未完成的清理可以在之后重试；不能把一次临时异常理解为事实记录已经丢失。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class DocumentMaintenance {

  private final JdbcTemplate jdbc;
  private final DocumentCache cache;
  private final DocumentStorage storage;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public DocumentMaintenance(JdbcTemplate jdbc, DocumentCache cache, DocumentStorage storage) {
    this.jdbc = jdbc;
    this.cache = cache;
    this.storage = storage;
  }

  @Scheduled(
    fixedDelayString = "${app.document-maintenance-delay:5000}",
    initialDelayString = "${app.document-maintenance-delay:5000}"
  )
  /**
   * 重试已有工作，沿用当前业务的状态与幂等规则。
   */
  public void retry() {
    // 只处理已提交任务；幂等删除支持多个实例重复取到同一行。
    for (var row : jdbc.queryForList(
      "SELECT id,document_id,revision FROM document_cache_eviction ORDER BY id LIMIT 100"
    )) {
      long id = ((Number) row.get("id")).longValue();
      try {
        cache.evict(
          ((Number) row.get("document_id")).longValue(),
          ((Number) row.get("revision")).longValue()
        );
        jdbc.update("DELETE FROM document_cache_eviction WHERE id=?", id);
      } catch (Exception e) {
        jdbc.update("UPDATE document_cache_eviction SET attempts=attempts+1 WHERE id=?", id);
      }
    }
    for (var row : jdbc.queryForList(
      "SELECT id,object_key FROM document_file_cleanup ORDER BY id LIMIT 100"
    )) {
      long id = ((Number) row.get("id")).longValue();
      try {
        storage.delete(row.get("object_key").toString());
        jdbc.update("DELETE FROM document_file_cleanup WHERE id=?", id);
      } catch (Exception e) {
        jdbc.update("UPDATE document_file_cleanup SET attempts=attempts+1 WHERE id=?", id);
      }
    }
  }
}
