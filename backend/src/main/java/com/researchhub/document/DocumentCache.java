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

/**
 * 文档元数据缓存与访问检查。缓存能减少重复读取，但访问范围必须根据当前有效状态判断；Key 包含版本等信息，未命中时回源数据库，写操作通过失效路径避免继续展示旧内容。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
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
  private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>(
    "if redis.call('GET',KEYS[1])==ARGV[1] then return redis.call('DEL',KEYS[1]) else return" +
      " 0 end",
    Long.class
  );

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public DocumentCache(
    DocumentRepository repository,
    StringRedisTemplate redis,
    ObjectMapper json,
    @Value("${app.redis-prefix}") String prefix,
    @Value("${app.document-cache-enabled}") boolean enabled
  ) {
    this.repository = repository;
    this.redis = redis;
    this.json = json;
    this.prefix = prefix;
    this.enabled = enabled;
  }

  /**
   * 构造或校验当前模块使用的键；键的格式与作用域见下面实现。
   */
  public String key(long id, long revision) {
    return prefix + "cache:doc:" + id + ":v:" + revision;
  }

  /**
   * 构造缺失文档的短期缓存键。
   */
  private String missingKey(long id) {
    return prefix + "cache:doc:missing:" + id;
  }

  /**
   * 读取/校验文档的访问事实；可见范围与当前状态共同决定能否继续读取。
   */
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
    Access access = repository.access(id, user);
    if (access == null) {
      if (enabled) try {
        redis.opsForValue().set(missingKey(id), "1", Duration.ofSeconds(30));
      } catch (org.springframework.dao.DataAccessException ignored) {}
      throw missing();
    }
    // 缓存只在权限校验之后使用；包括管理员，也不能读取其他人的私人元数据或正文。
    if (
      access.status().equals("DELETED") ||
      (access.visibility().equals("PRIVATE") && access.ownerId() != user.id) ||
      (access.visibility().equals("PUBLIC") &&
        user.role != 1 &&
        (!access.status().equals("ACTIVE") || !access.publicAllowed()))
    ) throw missing();
    return access;
  }

  /**
   * 构造记录不存在或不可访问的业务错误。
   */
  public static ApiException missing() {
    return new ApiException(404, "DOCUMENT_NOT_FOUND", "文档不存在或无权访问");
  }

  /**
   * 读取文档展示元数据，区别于原文件内容与访问控制事实。
   */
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
        if (
          Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lock, owner, Duration.ofSeconds(10)))
        ) {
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
                Duration.ofSeconds(600 + ThreadLocalRandom.current().nextInt(601))
              );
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
      if (!fallback.tryAcquire()) throw new ApiException(
        503,
        "DOCUMENT_BUSY",
        "服务繁忙，请稍后重试"
      );
      try {
        return load(access);
      } finally {
        fallback.release();
      }
    }
  }

  /**
   * 缓存回源时读取数据库记录。
   */
  private Metadata load(Access access) {
    metadataQueries.increment();
    Metadata result = repository.metadata(access.id(), access.revision());
    if (result == null) throw new ApiException(409, "DOCUMENT_CHANGED", "文档已更新，请重新加载");
    return result;
  }

  /**
   * 把输入编码成当前存储/传输格式；结合返回类型分辨 JSON 序列化与密码编码。
   */
  private String encode(Metadata value) {
    try {
      return json.writeValueAsString(value);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 把缓存或传输文本恢复为对应结构。
   */
  private Metadata decode(String value) {
    try {
      return json.readValue(value, Metadata.class);
    } catch (Exception e) {
      throw new IllegalStateException("Invalid metadata cache", e);
    }
  }

  /**
   * 删除指定文档/版本的缓存条目。
   */
  public void evict(long id, long revision) {
    redis.delete(List.of(key(id, revision), missingKey(id)));
  }

  /**
   * 返回当前模块的诊断统计，供管理或性能验收使用。
   */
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
      lockWaits.sum()
    );
  }
}
