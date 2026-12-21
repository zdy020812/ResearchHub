package com.researchhub.im;

import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 消息提交后异步发布通知。Redis 暂时失败则事务回滚保留待发记录，多实例通过行锁协调。 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ImOutbox {

  private final JdbcTemplate db;
  private final StringRedisTemplate redis;
  private final String namespace;
  private final boolean enabled;

  public ImOutbox(
    JdbcTemplate db,
    StringRedisTemplate redis,
    @Value("${app.redis-prefix}") String namespace,
    @Value("${app.im-maintenance-enabled:true}") boolean enabled
  ) {
    this.db = db;
    this.redis = redis;
    this.namespace = namespace;
    this.enabled = enabled;
  }

  @Scheduled(fixedDelay = 500, initialDelay = 3000)
  @Transactional
  public void publish() {
    if (!enabled) return;
    var rows = db.queryForList(
      "SELECT id,user_id FROM im_outbox WHERE namespace=? ORDER BY id LIMIT 100 FOR UPDATE SKIP LOCKED",
      namespace
    );
    Set<Long> recipients = new LinkedHashSet<>();
    for (var row : rows) recipients.add(((Number) row.get("user_id")).longValue());
    for (long user : recipients) redis.convertAndSend(namespace + "im:events", Long.toString(user));
    for (var row : rows)
      db.update("DELETE FROM im_outbox WHERE namespace=? AND id=?", namespace, row.get("id"));
  }
}
