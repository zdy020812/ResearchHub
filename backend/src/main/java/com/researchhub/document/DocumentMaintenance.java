package com.researchhub.document;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DocumentMaintenance {
  private final JdbcTemplate jdbc;
  private final DocumentCache cache;
  private final DocumentStorage storage;

  public DocumentMaintenance(JdbcTemplate jdbc, DocumentCache cache, DocumentStorage storage) {
    this.jdbc = jdbc;
    this.cache = cache;
    this.storage = storage;
  }

  @Scheduled(
      fixedDelayString = "${app.document-maintenance-delay:5000}",
      initialDelayString = "${app.document-maintenance-delay:5000}")
  public void retry() {
    // 只处理已提交任务；幂等删除支持多个实例重复取到同一行。
    for (var row :
        jdbc.queryForList(
            "SELECT id,document_id,revision FROM document_cache_eviction ORDER BY id LIMIT 100")) {
      long id = ((Number) row.get("id")).longValue();
      try {
        cache.evict(
            ((Number) row.get("document_id")).longValue(),
            ((Number) row.get("revision")).longValue());
        jdbc.update("DELETE FROM document_cache_eviction WHERE id=?", id);
      } catch (Exception e) {
        jdbc.update("UPDATE document_cache_eviction SET attempts=attempts+1 WHERE id=?", id);
      }
    }
    for (var row :
        jdbc.queryForList(
            "SELECT id,object_key FROM document_file_cleanup ORDER BY id LIMIT 100")) {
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
