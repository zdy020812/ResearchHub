package com.researchhub.community;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 社区可重建的 Redis 投影。点赞/热榜用 ZSet，关注用 Set，签到用 Bitmap，访问用 HyperLogLog。SQL 版本与待处理标记控制重建，Redis 中有某个 ID 并不等于成员有读取正文的权限。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class CommunityProjection {

  final JdbcTemplate db;
  final StringRedisTemplate redis;
  final String ns;
  final TransactionTemplate tx;
  final CommunityClock clock;
  final DefaultRedisScript<Long> replace = new DefaultRedisScript<>();

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public CommunityProjection(
    JdbcTemplate db,
    StringRedisTemplate redis,
    TransactionTemplate tx,
    CommunityClock clock,
    @Value("${app.redis-prefix}") String ns
  ) {
    this.db = db;
    this.redis = redis;
    this.tx = tx;
    this.clock = clock;
    this.ns = ns;
    replace.setLocation(new ClassPathResource("redis/community_projection.lua"));
    replace.setResultType(Long.class);
  }

  /**
   * 构造或校验当前模块使用的键；键的格式与作用域见下面实现。
   */
  String key(String kind, String subject) {
    return ns + "community:" + kind.toLowerCase(Locale.ROOT) + ":" + subject;
  }

  /**
   * 递增持久化投影版本并置为待处理，后台可继续重建。
   */
  void touch(String kind, String subject) {
    db.update(
      "INSERT INTO community_projection(namespace,kind,subject) VALUES(?,?,?) ON DUPLICATE KEY UPDATE revision=revision+1,dirty=TRUE",
      ns,
      kind,
      subject
    );
  }

  /**
   * 笔记变化后标记受影响的公开列表、动态、统计等投影待更新。
   */
  void postChanged(long author) {
    touch("HOT", clock.today().toString());
    db.update(
      "INSERT INTO community_projection(namespace,kind,subject) SELECT namespace,'FEED',CAST(follower_id AS CHAR) FROM community_follow WHERE namespace=? AND followee_id=? ON DUPLICATE KEY UPDATE revision=revision+1,dirty=TRUE",
      ns,
      author
    );
  }

  /**
   * 成员状态变化后标记受影响的社区投影，后续读取仍检查 SQL 可见性。
   */
  public void membershipChanged() {
    db.update(
      "UPDATE community_projection SET revision=revision+1,dirty=TRUE WHERE namespace=? AND kind IN ('FOLLOW','FEED','HOT','LIKES')",
      ns
    );
  }

  /** SQL revision and a Redis marker also detect complete or individual-key eviction. */
  /**
   * 核对投影版本，需要时回源重建后再使用。
   */
  public boolean ensure(String kind, String subject) {
    try {
      return Boolean.TRUE.equals(
        tx.execute(status -> {
          db.update(
            "INSERT IGNORE INTO community_projection(namespace,kind,subject) VALUES(?,?,?)",
            ns,
            kind,
            subject
          );
          var state = db.queryForMap(
            "SELECT revision FROM community_projection WHERE namespace=? AND kind=? AND subject=? FOR UPDATE",
            ns,
            kind,
            subject
          );
          String version = state.get("revision").toString(),
            k = key(kind, subject);
          String cached = redis.opsForValue().get(k + ":v");
          boolean exists = Boolean.TRUE.equals(redis.hasKey(k));
          if (
            !(version.equals(cached) && exists) && !((version + ":empty").equals(cached) && !exists)
          ) {
            var args = new ArrayList<String>();
            args.add(
              switch (kind) {
                case "FOLLOW" -> "S";
                case "SIGN" -> "B";
                case "UV" -> "H";
                default -> "Z";
              }
            );
            args.add(version);
            args.add(kind.equals("SIGN") ? "34560000" : kind.equals("UV") ? "7776000" : "604800");
            switch (kind) {
              case "FOLLOW" -> db.queryForList(
                "SELECT f.followee_id FROM community_follow f JOIN app_user u ON u.id=f.followee_id AND u.status=1 WHERE f.namespace=? AND f.follower_id=?",
                ns,
                Long.parseLong(subject)
              ).forEach(r -> args.add(r.get("followee_id").toString()));
              case "LIKES" -> db.queryForList(
                "SELECT r.user_id,UNIX_TIMESTAMP(r.created_at) AS score FROM community_reaction r JOIN app_user u ON u.id=r.user_id AND u.status=1 WHERE r.namespace=? AND r.post_id=? AND r.kind='LIKE'",
                ns,
                Long.parseLong(subject)
              ).forEach(r -> {
                args.add(r.get("score").toString());
                args.add(r.get("user_id").toString());
              });
              case "FEED" -> db.queryForList(
                "SELECT p.id,p.publish_seq FROM community_post p JOIN app_user u ON u.id=p.author_id AND u.status=1 JOIN community_follow f ON f.namespace=p.namespace AND f.followee_id=p.author_id WHERE p.namespace=? AND f.follower_id=? AND p.visibility='PUBLIC' AND p.deleted=FALSE AND p.hidden=FALSE",
                ns,
                Long.parseLong(subject)
              ).forEach(r -> {
                args.add(r.get("publish_seq").toString());
                args.add(r.get("id").toString());
              });
              case "HOT" -> hotRows().forEach(r -> {
                args.add(r.get("score").toString());
                args.add(r.get("id").toString());
              });
              case "SIGN" -> {
                String[] parts = subject.split("/");
                long user = Long.parseLong(parts[0]);
                YearMonth month = YearMonth.parse(parts[1]);
                db.queryForList(
                  "SELECT DAY(day)-1 AS offset_day FROM community_checkin WHERE namespace=? AND user_id=? AND day>=? AND day<?",
                  ns,
                  user,
                  month.atDay(1),
                  month.plusMonths(1).atDay(1)
                ).forEach(r -> args.add(r.get("offset_day").toString()));
              }
              case "UV" -> db.queryForList(
                "SELECT user_id FROM community_visit WHERE namespace=? AND day=?",
                ns,
                LocalDate.parse(subject)
              ).forEach(r -> args.add(hash(ns + "community-uv:" + r.get("user_id"))));
              default -> throw new IllegalArgumentException("Unknown projection");
            }
            if (args.size() == 3) args.set(1, version + ":empty");
            redis.execute(replace, List.of(k, k + ":v"), args.toArray());
          }
          db.update(
            "UPDATE community_projection SET dirty=FALSE WHERE namespace=? AND kind=? AND subject=?",
            ns,
            kind,
            subject
          );
          return true;
        })
      );
    } catch (org.springframework.dao.DataAccessException e) {
      return false;
    }
  }

  /**
   * 从有效公开笔记及有效互动事实计算热榜候选。
   */
  List<Map<String, Object>> hotRows() {
    return db.queryForList(
      "SELECT p.id,(2*(SELECT COUNT(*) FROM community_reaction r JOIN app_user ru ON ru.id=r.user_id AND ru.status=1 WHERE r.namespace=p.namespace AND r.post_id=p.id AND r.kind='LIKE')+3*(SELECT COUNT(*) FROM community_reaction r JOIN app_user ru ON ru.id=r.user_id AND ru.status=1 WHERE r.namespace=p.namespace AND r.post_id=p.id AND r.kind='FAVORITE')+(SELECT COUNT(*) FROM community_comment c JOIN app_user cu ON cu.id=c.author_id AND cu.status=1 WHERE c.namespace=p.namespace AND c.post_id=p.id AND c.deleted=FALSE)) AS score FROM community_post p JOIN app_user u ON u.id=p.author_id AND u.status=1 WHERE p.namespace=? AND p.visibility='PUBLIC' AND p.hidden=FALSE AND p.deleted=FALSE AND p.published_at>=? ORDER BY score DESC,p.id DESC",
      ns,
      Timestamp.from(
        clock.today().minusDays(6).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant()
      )
    );
  }

  /**
   * 重建/补齐持久化待处理的社区 Redis 投影。
   */
  public void reconcile() {
    for (var row : db.queryForList(
      "SELECT kind,subject FROM community_projection WHERE namespace=? AND dirty=TRUE LIMIT 32",
      ns
    ))
      ensure(row.get("kind").toString(), row.get("subject").toString());
  }

  /**
   * 生成摘要，供稳定标识、请求比较或匿名化 Key 使用；摘要与可解密的密文含义不同。
   */
  static String hash(String s) {
    try {
      return HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))
      );
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
