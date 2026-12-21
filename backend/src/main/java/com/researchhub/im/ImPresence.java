package com.researchhub.im;

import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

/** 在线状态以各浏览器连接的短期心跳为准，Redis 过期后自动显示离线。 */
@Component
public class ImPresence {

  private final StringRedisTemplate redis;
  private final String namespace;

  public ImPresence(StringRedisTemplate redis, @Value("${app.redis-prefix}") String namespace) {
    this.redis = redis;
    this.namespace = namespace;
  }

  private String key(long user) {
    return namespace + "im:presence:" + user;
  }

  /** 每个连接拥有独立成员标识，多设备登录时关闭其中一个窗口不会使其他连接离线。 */
  public void touch(long user, String connection) {
    long now = System.currentTimeMillis();
    redis.opsForZSet().removeRangeByScore(key(user), 0, now);
    redis.opsForZSet().add(key(user), connection, now + 45000);
    redis.expire(key(user), Duration.ofSeconds(60));
  }

  public void disconnect(long user, String connection) {
    redis.opsForZSet().remove(key(user), connection);
  }

  public boolean online(long user) {
    try {
      Long count = redis
        .opsForZSet()
        .count(key(user), System.currentTimeMillis() + 1, Double.POSITIVE_INFINITY);
      return count != null && count > 0;
    } catch (RuntimeException e) {
      // 在线提示是辅助信息，消息历史取自 MySQL；Redis 暂时不可用时不影响历史读取。
      return false;
    }
  }
}
