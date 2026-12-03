package com.researchhub.document;

import static com.researchhub.document.Documents.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.*;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class DocumentCache {
  private final DocumentRepository repository;
  private final StringRedisTemplate redis;
  private final ObjectMapper json;
  private final String prefix;
  private final boolean enabled;
  private final Semaphore fallback = new Semaphore(16);
  private final LongAdder accessQueries = new LongAdder(),
      metadataQueries = new LongAdder(),
      hits = new LongAdder(),
      misses = new LongAdder(),
      nullHits = new LongAdder(),
      lockWaits = new LongAdder();
  // Lua 比较锁持有者后再删除，防止请求超时后误删另一个请求的新锁。
  private static final DefaultRedisScript<Long> UNLOCK =
      new DefaultRedisScript<>(
          "if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) else return"
              + " 0 end",
          Long.class);

  public DocumentCache(
      DocumentRepository repository,
      StringRedisTemplate redis,
      ObjectMapper json,
      @Value("${app.redis-prefix}") String prefix,
      @Value("${app.document-cache-enabled}") boolean enabled) {
    this.repository = repository;
    this.redis = redis;
    this.json = json;
    this.prefix = prefix;
    this.enabled = enabled;
  }

  public String key(long id, long revision) {
    return prefix + "cache:doc:" + id + ":v:" + revision;
  }

  private String missingKey(long id) {
    return prefix + "cache:doc:missing:" + id;
  }

  public Access access(long id, User user) {
    if (id < 1) throw missing();
    if (enabled) {
      try {
        if ("1".equals(redis.opsForValue().get(missingKey(id)))) {
          nullHits.increment();
          throw missing();
        }
      } catch (org.springframework.dao.DataAccessException e) {
        /* 鉴权仍走权威数据库，不能放宽权限。 */
      }
    }
    accessQueries.increment();
    Access access = repository.access(id);
    if (access == null) {
      if (enabled)
        try {
          redis.opsForValue().set(missingKey(id), "1", Duration.ofSeconds(30));
        } catch (org.springframework.dao.DataAccessException ignored) {
        }
      throw missing();
    }
    // 缓存只在权限校验之后使用；包括管理员，也不能读取其他人的私人元数据或正文。
    if (access.status().equals("DELETED")
        || (access.visibility().equals("PRIVATE") && access.ownerId() != user.id)
        || (access.visibility().equals("PUBLIC")
            && !access.status().equals("ACTIVE")
            && user.role != 1)) throw missing();
    return access;
  }

  public static ApiException missing() {
    return new ApiException(404, "DOCUMENT_NOT_FOUND", "文档不存在或无权访问");
  }

  public Metadata metadata(Access access) {
    if (!enabled) return load(access);
    String key = key(access.id(), access.revision()),
        lock = prefix + "lock:doc:" + access.id() + ":v:" + access.revision(),
        owner = UUID.randomUUID().toString();
    try {
      String value = redis.opsForValue().get(key);
      if (value != null) {
        hits.increment();
        return decode(value);
      }
      misses.increment();
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
      while (System.nanoTime() < deadline) {
        if (Boolean.TRUE.equals(
            redis.opsForValue().setIfAbsent(lock, owner, Duration.ofSeconds(10)))) {
          try {
            value = redis.opsForValue().get(key);
            if (value != null) {
              hits.increment();
              return decode(value);
            }
            Metadata result = load(access);
            redis
                .opsForValue()
                .set(
                    key,
                    encode(result),
                    Duration.ofSeconds(600 + ThreadLocalRandom.current().nextInt(601)));
            return result;
          } finally {
            redis.execute(UNLOCK, List.of(lock), owner);
          }
        }
        lockWaits.increment();
        Thread.sleep(10);
        value = redis.opsForValue().get(key);
        if (value != null) {
          hits.increment();
          return decode(value);
        }
      }
      throw new ApiException(503, "DOCUMENT_BUSY", "文档正在加载，请稍后重试");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new ApiException(503, "DOCUMENT_BUSY", "请求已中断，请重试");
    } catch (org.springframework.dao.DataAccessException e) {
      // 缓存故障时只允许有界回源，不能让全部并发请求直接冲击数据库。
      if (!fallback.tryAcquire()) throw new ApiException(503, "DOCUMENT_BUSY", "服务繁忙，请稍后重试");
      try {
        return load(access);
      } finally {
        fallback.release();
      }
    }
  }

  private Metadata load(Access access) {
    metadataQueries.increment();
    Metadata result = repository.metadata(access.id(), access.revision());
    if (result == null) throw new ApiException(409, "DOCUMENT_CHANGED", "文档已更新，请重新加载");
    return result;
  }

  private String encode(Metadata value) {
    try {
      return json.writeValueAsString(value);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private Metadata decode(String value) {
    try {
      return json.readValue(value, Metadata.class);
    } catch (Exception e) {
      throw new IllegalStateException("Invalid metadata cache", e);
    }
  }

  public void evict(long id, long revision) {
    redis.delete(List.of(key(id, revision), missingKey(id)));
  }

  public Map<String, Object> stats() {
    return Map.of(
        "enabled",
        enabled,
        "accessQueries",
        accessQueries.sum(),
        "metadataQueries",
        metadataQueries.sum(),
        "hits",
        hits.sum(),
        "misses",
        misses.sum(),
        "nullHits",
        nullHits.sum(),
        "lockWaits",
        lockWaits.sum());
  }
}
