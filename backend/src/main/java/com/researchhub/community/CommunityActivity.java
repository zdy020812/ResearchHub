package com.researchhub.community;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.sql.Timestamp;
import java.time.*;
import java.util.*;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

/**
 * 社区活跃记录与统计。日历、访问去重和趋势使用不同统计口径；HyperLogLog 是近似去重，不是精确计数。新定位打卡请读 AttendanceService，旧签到入口保留兼容行为。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class CommunityActivity {

  final CommunityService community;
  final CommunityProjection projection;
  final CommunityClock clock;
  final DefaultRedisScript<List> bits = new DefaultRedisScript<>(
    "return redis.call('BITFIELD',KEYS[1],'GET','u31','0')",
    List.class
  );

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public CommunityActivity(
    CommunityService community,
    CommunityProjection projection,
    CommunityClock clock
  ) {
    this.community = community;
    this.projection = projection;
    this.clock = clock;
  }

  /**
   * 处理旧签到入口的兼容行为；新定位签到/签退见 AttendanceService。
   */
  public Map<String, Object> checkin(User user) {
    boolean created = Boolean.TRUE.equals(
      community.tx.execute(s -> {
        community.actor(user);
        int n = community.db.update(
          "INSERT IGNORE INTO community_checkin(namespace,user_id,day,created_at) VALUES(?,?,?,?)",
          community.ns,
          user.id,
          clock.today(),
          community.now()
        );
        if (n > 0) projection.touch("SIGN", user.id + "/" + YearMonth.from(clock.today()));
        return n > 0;
      })
    );
    var result = new LinkedHashMap<>(calendar(user, YearMonth.from(clock.today()).toString()));
    result.put("created", created);
    return result;
  }

  /**
   * 读取某成员在指定日期是否已签到，用于日历与连续天数计算。
   */
  Set<Integer> signed(User user, YearMonth month) {
    String subject = user.id + "/" + month;
    if (projection.ensure("SIGN", subject)) try {
      var values = projection.redis.execute(bits, List.of(projection.key("SIGN", subject)));
      if (values != null && !values.isEmpty()) {
        long value = ((Number) values.get(0)).longValue();
        var result = new LinkedHashSet<Integer>();
        for (int i = 1; i <= month.lengthOfMonth(); i++) if (
          (value & (1L << (31 - i))) != 0
        ) result.add(i);
        return result;
      }
    } catch (org.springframework.dao.DataAccessException ignored) {}
    var result = new LinkedHashSet<Integer>();
    for (var r : community.db.queryForList(
      "SELECT DAY(day) AS day FROM community_checkin WHERE namespace=? AND user_id=? AND day>=? AND day<?",
      community.ns,
      user.id,
      month.atDay(1),
      month.plusMonths(1).atDay(1)
    ))
      result.add(((Number) r.get("day")).intValue());
    return result;
  }

  /**
   * 读取北京时间签到日历及连续签到信息。
   */
  public Map<String, Object> calendar(User user, String requested) {
    YearMonth month;
    try {
      month = YearMonth.parse(requested);
    } catch (Exception e) {
      throw new ApiException(400, "BAD_MONTH", "月份格式应为 YYYY-MM");
    }
    if (
      month.isAfter(YearMonth.from(clock.today())) || month.isBefore(YearMonth.of(2020, 1))
    ) throw new ApiException(400, "BAD_MONTH", "请选择2020年至当前月份");
    var days = signed(user, month);
    var months = new HashMap<YearMonth, Set<Integer>>();
    months.put(month, days);
    LocalDate day = clock.today();
    var current = months.computeIfAbsent(YearMonth.from(day), m -> signed(user, m));
    boolean today = current.contains(day.getDayOfMonth());
    if (!today) day = day.minusDays(1);
    int streak = 0;
    while (streak < 36600) {
      YearMonth m = YearMonth.from(day);
      if (!months.computeIfAbsent(m, key -> signed(user, key)).contains(day.getDayOfMonth())) break;
      streak++;
      day = day.minusDays(1);
    }
    return Map.of(
      "month",
      month.toString(),
      "days",
      days,
      "monthTotal",
      days.size(),
      "streak",
      streak,
      "signedToday",
      today,
      "today",
      clock.today().toString(),
      "timezone",
      "Asia/Shanghai"
    );
  }

  /**
   * 幂等记录当前成员当天的社区访问，供活跃统计使用。
   */
  public void visit(User user) {
    community.tx.executeWithoutResult(s -> {
      community.actor(user);
      int n = community.db.update(
        "INSERT IGNORE INTO community_visit(namespace,day,user_id,created_at) VALUES(?,?,?,?)",
        community.ns,
        clock.today(),
        user.id,
        community.now()
      );
      if (n > 0) projection.touch("UV", clock.today().toString());
    });
  }

  record Visitors(long value, boolean approximate) {}

  /**
   * 按日期窗口汇总独立访问人数，保留近似统计与 SQL 回退的口径差异。
   */
  Visitors visitors(LocalDate from, LocalDate to) {
    var keys = new ArrayList<String>();
    boolean available = true;
    for (LocalDate day = from; !day.isAfter(to); day = day.plusDays(1)) {
      String subject = day.toString();
      available &= projection.ensure("UV", subject);
      keys.add(projection.key("UV", subject));
    }
    if (available) try {
      return new Visitors(
        Objects.requireNonNull(
          projection.redis.opsForHyperLogLog().size(keys.toArray(String[]::new))
        ),
        true
      );
    } catch (org.springframework.dao.DataAccessException ignored) {}
    return new Visitors(
      community.count(
        "SELECT COUNT(DISTINCT user_id) FROM community_visit WHERE namespace=? AND day>=? AND day<=?",
        community.ns,
        from,
        to
      ),
      false
    );
  }

  /**
   * 按公开口径组合社区趋势和活跃统计，区分近似去重与精确回退。
   */
  public Map<String, Object> statistics(User admin, int days) {
    community.admin(admin);
    if (days != 7 && days != 30) throw new ApiException(400, "BAD_PERIOD", "统计周期可选7天或30天");
    LocalDate end = clock.today(),
      start = end.minusDays(days - 1);
    var uv = visitors(start, end);
    String ns = community.ns;
    var totals = new LinkedHashMap<String, Object>();
    totals.put("members", community.count("SELECT COUNT(*) FROM app_user WHERE status=1"));
    totals.put(
      "publicPosts",
      community.count(
        "SELECT COUNT(*) FROM community_post p JOIN app_user u ON u.id=p.author_id WHERE p.namespace=? AND " +
          CommunityService.PUBLIC,
        ns
      )
    );
    totals.put(
      "comments",
      community.count(
        "SELECT COUNT(*) FROM community_comment c JOIN community_post p ON p.id=c.post_id AND p.namespace=c.namespace JOIN app_user u ON u.id=p.author_id JOIN app_user cu ON cu.id=c.author_id AND cu.status=1 WHERE c.namespace=? AND c.deleted=FALSE AND " +
          CommunityService.PUBLIC,
        ns
      )
    );
    totals.put(
      "likes",
      community.count(
        "SELECT COUNT(*) FROM community_reaction r JOIN community_post p ON p.id=r.post_id AND p.namespace=r.namespace JOIN app_user u ON u.id=p.author_id JOIN app_user ru ON ru.id=r.user_id AND ru.status=1 WHERE r.namespace=? AND r.kind='LIKE' AND " +
          CommunityService.PUBLIC,
        ns
      )
    );
    totals.put(
      "follows",
      community.count(
        "SELECT COUNT(*) FROM community_follow f JOIN app_user a ON a.id=f.follower_id AND a.status=1 JOIN app_user b ON b.id=f.followee_id AND b.status=1 WHERE f.namespace=?",
        ns
      )
    );
    totals.put(
      "checkins",
      community.count(
        "SELECT COUNT(*) FROM community_checkin WHERE namespace=? AND day>=? AND day<=?",
        ns,
        start,
        end
      )
    );
    var series = new ArrayList<Map<String, Object>>();
    for (LocalDate day = start; !day.isAfter(end); day = day.plusDays(1)) {
      Instant from = day.atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant(),
        to = day.plusDays(1).atStartOfDay(ZoneId.of("Asia/Shanghai")).toInstant();
      var daily = visitors(day, day);
      series.add(
        Map.of(
          "day",
          day.toString(),
          "visitors",
          daily.value(),
          "approximate",
          daily.approximate(),
          "posts",
          community.count(
            "SELECT COUNT(*) FROM community_post p JOIN app_user u ON u.id=p.author_id WHERE p.namespace=? AND " +
              CommunityService.PUBLIC +
              " AND p.published_at>=? AND p.published_at<?",
            ns,
            Timestamp.from(from),
            Timestamp.from(to)
          ),
          "checkins",
          community.count(
            "SELECT COUNT(*) FROM community_checkin WHERE namespace=? AND day=?",
            ns,
            day
          )
        )
      );
    }
    return Map.of(
      "from",
      start.toString(),
      "to",
      end.toString(),
      "timezone",
      "Asia/Shanghai",
      "generatedAt",
      clock.now().toString(),
      "totals",
      totals,
      "visitors",
      Map.of(
        "value",
        uv.value(),
        "approximate",
        uv.approximate(),
        "scope",
        "已登录成员主动打开社区；同一成员跨日去重，不包含匿名访客"
      ),
      "series",
      series,
      "rules",
      List.of(
        "公开笔记、点赞和评论仅统计当前可见且相关账号有效的记录；下架或撤回后不再计入。",
        "发布趋势以当前版本最近一次公开时间归日；打卡活跃人数按北京时间成员与日期去重，多次签到或签退只计一个活跃人日；具体时长见打卡管理。",
        "访问人数使用 HyperLogLog，属于近似统计；Redis不可用时回退数据库精确去重并标注。",
        "成员数为平台当前启用账号总数，其余指标限定社区，不读取私人文档或对话。"
      )
    );
  }
}
