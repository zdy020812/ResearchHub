package com.researchhub.auth;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.researchhub.common.ApiException;
import com.researchhub.settings.VerificationMailSender;
import com.researchhub.user.User;
import com.researchhub.user.UserMapper;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.stereotype.Service;

/**
 * 认证业务中心：验证码发送、两种登录、Redis 会话、CSRF 校验、资料修改与退出。MySQL 保存用户事实，Redis 保存有期限的会话与频控计数。请求通过 authenticate 后，把用户放入 request attribute，后续接口通过 current 取得身份。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class AuthService {

  private static final Pattern EMAIL = Pattern.compile(
    "^[^@\\s]{1,64}@[^@\\s]{1,180}\\.[^@\\s]{2,}$"
  );
  private static final DefaultRedisScript<Long> RATE = script("rate_limit");
  private static final DefaultRedisScript<Long> CONSUME = script("consume_code");
  private static final DefaultRedisScript<Long> CREATE_SESSION = script("create_session");
  private static final DefaultRedisScript<Long> RENEW_SESSION = script("renew_session");
  private final StringRedisTemplate redis;
  private final UserMapper users;
  private final JdbcTemplate jdbc;
  private final VerificationMailSender mail;
  private final Passwords passwords;
  private final SecureRandom random = new SecureRandom();
  private final String prefix;
  private final boolean secure;
  private final String mailFrom;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AuthService(
    StringRedisTemplate redis,
    UserMapper users,
    JdbcTemplate jdbc,
    VerificationMailSender mail,
    Passwords passwords,
    @Value("${app.redis-prefix}") String prefix,
    @Value("${app.cookie-secure:false}") boolean secure,
    @Value("${app.mail-from}") String mailFrom
  ) {
    this.redis = redis;
    this.users = users;
    this.jdbc = jdbc;
    this.mail = mail;
    this.passwords = passwords;
    this.prefix = prefix;
    this.secure = secure;
    this.mailFrom = mailFrom;
  }

  /**
   * 从 classpath 加载 Lua 文件并声明结果类型，redis.execute 据此转换脚本返回值。
   */
  private static DefaultRedisScript<Long> script(String name) {
    DefaultRedisScript<Long> script = new DefaultRedisScript<>();
    script.setLocation(new ClassPathResource("redis/" + name + ".lua"));
    script.setResultType(Long.class);
    return script;
  }

  /**
   * 生成摘要，供稳定标识、请求比较或匿名化 Key 使用；摘要与可解密的密文含义不同。
   */
  public static String hash(String value) {
    try {
      return HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))
      );
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 统一邮箱的空白与大小写，并校验合法性，保证同一邮箱使用一致的查找键。
   */
  public static String normalizeEmail(String raw) {
    String email = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    if (email.length() > 254 || !EMAIL.matcher(email).matches()) {
      throw new ApiException(400, "BAD_EMAIL", "邮箱格式无效");
    }
    return email;
  }

  /**
   * 用安全随机源生成令牌，编码成适合 Cookie/请求头传输的文本。
   */
  private String token() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  /**
   * 使用 Redis 原子计数限制时间窗内的操作次数。
   */
  private void limit(String key, int max, Duration window) {
    Long count = redis.execute(RATE, List.of(prefix + key), Long.toString(window.toSeconds()));
    if (count == null || count > max) throw new ApiException(
      429,
      "RATE_LIMIT",
      "操作过于频繁，请稍后再试"
    );
  }

  /**
   * 校验邮箱与发送频率，保存有期限的验证码摘要后发送邮件；发送失败撤销本次验证码和冷却状态。
   */
  public void sendCode(String raw, String ip) {
    // 先规范账号，再构造限流键和查询条件，避免大小写/前后空格形成不同身份。
    String email = normalizeEmail(raw);
    String emailHash = hash(email);
    limit("rate:code:ip:" + hash(ip), 20, Duration.ofHours(1));
    limit("rate:code:email:" + emailHash, 10, Duration.ofHours(1));
    // SET NX + TTL 让多个实例共享 60 秒发送间隔。
    String cooldownKey = prefix + "rate:code:cooldown:" + emailHash;
    if (
      !Boolean.TRUE.equals(
        redis.opsForValue().setIfAbsent(cooldownKey, "1", Duration.ofSeconds(60))
      )
    ) {
      throw new ApiException(429, "RATE_LIMIT", "操作过于频繁，请稍后再试");
    }
    String code = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
    String key = prefix + "auth:code:" + emailHash;
    redis.opsForValue().set(key, hash(email + ":" + code), Duration.ofMinutes(5));
    redis.delete(prefix + "auth:attempts:" + emailHash);
    SimpleMailMessage message = new SimpleMailMessage();
    message.setFrom(mailFrom);
    message.setTo(email);
    message.setSubject("ResearchHub 登录验证码");
    message.setText("验证码：" + code + "，5 分钟内有效。请勿转发。");
    try {
      mail.send(message);
    } catch (Exception e) {
      redis.delete(key);
      redis.delete(cooldownKey);
      throw new ApiException(503, "MAIL_UNAVAILABLE", "邮件服务暂不可用，请稍后再试");
    }
  }

  /**
   * 处理验证码登录：原子消费验证码，按需创建普通用户，成功后建立会话。
   */
  public User login(
    String raw,
    String code,
    String ip,
    boolean rememberMe,
    HttpServletResponse response
  ) {
    // 先规范账号，再构造限流键和查询条件，避免大小写/前后空格形成不同身份。
    String email = normalizeEmail(raw);
    String emailHash = hash(email);
    limit("rate:login:ip:" + hash(ip), 30, Duration.ofHours(1));
    limit("rate:login:email:" + emailHash, 10, Duration.ofMinutes(15));
    if (code == null || !code.matches("\\d{6}")) throw invalidCode();
    // Lua 原子比较并删除摘要，并限制每个验证码最多尝试 5 次。
    // Lua把比较和消费验证码放在一次Redis操作里，两个并发登录不能都消费同一个验证码。
    Long ok = redis.execute(
      CONSUME,
      List.of(prefix + "auth:code:" + emailHash, prefix + "auth:attempts:" + emailHash),
      hash(email + ":" + code)
    );
    if (!Long.valueOf(1).equals(ok)) throw invalidCode();
    // 用户的角色、启停状态与密码摘要来自MySQL，不能信任请求里自报的身份字段。
    User user = find(email);
    if (user == null) {
      User created = new User();
      created.email = email;
      created.nickname = "";
      created.role = 0;
      created.status = 1;
      created.authVersion = 0L;
      try {
        users.insert(created);
        user = created;
      } catch (DuplicateKeyException e) {
        // email 唯一约束处理首次登录竞争；角色始终由服务端决定。
        user = find(email);
      }
    }
    if (user == null || user.status != 1) throw invalidCode();
    return createSession(user, rememberMe, response);
  }

  /**
   * 生成会话令牌和 CSRF 令牌，写入 Redis 并设置浏览器 Cookie；两种令牌用途不同。
   */
  private User createSession(User user, boolean rememberMe, HttpServletResponse response) {
    // 原始令牌只交给浏览器，Redis用其摘要定位会话，CSRF另生成独立随机值。
    String rawToken = token();
    String tokenHash = hash(rawToken);
    String csrf = token();
    int ttl = rememberMe ? 7 * 86400 : 1800;
    redis.execute(
      CREATE_SESSION,
      List.of(prefix + "auth:session:" + tokenHash, prefix + "auth:user:sessions:" + user.id),
      user.id.toString(),
      user.role.toString(),
      user.authVersion.toString(),
      Long.toString(Instant.now().getEpochSecond()),
      csrf,
      tokenHash,
      prefix + "auth:session:",
      Boolean.toString(rememberMe),
      Integer.toString(ttl)
    );
    cookie(response, "rh_session", rawToken, true, ttl);
    cookie(response, "rh_csrf", csrf, false, ttl);
    audit(user.id, "LOGIN", user.id, null);
    return user;
  }

  /**
   * 按查找条件读取已有记录；不存在时的空值/异常规则由调用方处理。
   */
  private User find(String email) {
    return users.selectOne(new QueryWrapper<User>().eq("email", email));
  }

  /**
   * 验证密码登录；先进行账号/IP频控，再比对 BCrypt，失败使用统一提示。
   */
  public User loginPassword(
    String raw,
    String password,
    String ip,
    boolean rememberMe,
    HttpServletResponse response
  ) {
    // 先规范账号，再构造限流键和查询条件，避免大小写/前后空格形成不同身份。
    String email = normalizeEmail(raw);
    // 两种登录方式共用尝试频控，避免切换登录方式绕过 IP 与账号限制。
    limit("rate:login:ip:" + hash(ip), 30, Duration.ofHours(1));
    limit("rate:login:email:" + hash(email), 10, Duration.ofMinutes(15));
    // 用户的角色、启停状态与密码摘要来自MySQL，不能信任请求里自报的身份字段。
    User user = find(email);
    boolean matches = passwords.matches(password, user == null ? null : user.passwordHash);
    if (!matches || user == null || user.status != 1) {
      throw new ApiException(400, "BAD_CREDENTIALS", "账号或密码错误");
    }
    return createSession(user, rememberMe, response);
  }

  /**
   * 仅更新当前成员的展示昵称，校验空白和控制字符，不允许修改角色等身份字段。
   */
  @org.springframework.transaction.annotation.Transactional
  public User updateNickname(User actor, String raw, String requestId) {
    // 昵称只影响展示；空白表示未设置，不影响登录凭据和其他设备的登录状态。
    String nickname = raw.replaceAll(
      "^[\\p{javaWhitespace}\\p{Zs}]+|[\\p{javaWhitespace}\\p{Zs}]+$",
      ""
    );
    if (nickname.codePoints().anyMatch(Character::isISOControl)) throw new ApiException(
      400,
      "BAD_NICKNAME",
      "昵称不能包含换行等控制字符"
    );
    // 只更新当前用户的昵称，避免把请求中的角色、状态等字段带入更新。
    int updated = users.update(
      null,
      new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<User>()
        .eq("id", actor.id)
        .eq("status", 1)
        .eq("auth_version", actor.authVersion)
        .set("nickname", nickname)
    );
    if (updated != 1) throw expired();
    audit(actor.id, "PROFILE_UPDATE", actor.id, requestId);
    return users.selectById(actor.id);
  }

  /**
   * 校验当前凭据，更新密码摘要和认证版本，撤销旧会话。
   */
  @org.springframework.transaction.annotation.Transactional
  public void changePassword(
    User actor,
    String currentPassword,
    String newPassword,
    String requestId
  ) {
    // FOR UPDATE锁定当前用户行；并发改密必须先后处理，认证版本递增才不会丢失。
    User user = users.selectOne(new QueryWrapper<User>().eq("id", actor.id).last("FOR UPDATE"));
    if (
      user == null || user.status != 1 || !user.authVersion.equals(actor.authVersion)
    ) throw expired();
    if (user.passwordHash != null && !passwords.matches(currentPassword, user.passwordHash)) {
      throw new ApiException(400, "BAD_CREDENTIALS", "当前密码错误");
    }
    user.passwordHash = passwords.encode(newPassword);
    // 旧会话保存的是旧认证版本；版本变化后，即使旧Cookie尚未过期也无法通过认证。
    user.authVersion++;
    users.updateById(user);
    audit(user.id, "PASSWORD_CHANGE", user.id, requestId);
    // 密码变更后撤销所有旧会话，防止原有登录状态继续使用。
    revoke(user.id);
  }

  /**
   * 统一构造验证码无效错误，避免通过错误文案区分账号状态。
   */
  private ApiException invalidCode() {
    // 未注册、禁用、错误和过期场景采用一致消息，避免枚举账户状态。
    return new ApiException(400, "BAD_CODE", "验证码无效或已过期");
  }

  /**
   * 为请求准备 CSRF Cookie；它用于请求校验，不代表已登录。
   */
  public void csrf(HttpServletRequest request, HttpServletResponse response) {
    String existing = cookieValue(request, "rh_csrf");
    cookie(response, "rh_csrf", existing == null ? token() : existing, false, 1800);
  }

  /**
   * 向响应写 Cookie，集中设置路径、期限及安全属性。
   */
  private void cookie(
    HttpServletResponse response,
    String name,
    String value,
    boolean httpOnly,
    int age
  ) {
    response.addHeader(
      "Set-Cookie",
      ResponseCookie.from(name, value)
        .path("/")
        .maxAge(age)
        .sameSite("Lax")
        .httpOnly(httpOnly)
        .secure(secure)
        .build()
        .toString()
    );
  }

  /**
   * 从请求 Cookie 中读取指定值，找不到时返回空值。
   */
  public static String cookieValue(HttpServletRequest request, String name) {
    if (request.getCookies() != null) {
      for (Cookie cookie : request.getCookies())
        if (name.equals(cookie.getName())) return cookie.getValue();
    }
    return null;
  }

  /**
   * 从 Cookie 找会话，核对账号状态、认证版本及写请求的 CSRF，再续期并把用户放进 request。
   */
  public User authenticate(HttpServletRequest request, HttpServletResponse response) {
    String rawToken = cookieValue(request, "rh_session");
    if (rawToken == null) throw new ApiException(401, "UNAUTHORIZED", "请先登录");
    String tokenHash = hash(rawToken);
    String key = prefix + "auth:session:" + tokenHash;
    Map<Object, Object> session = redis.opsForHash().entries(key);
    if (session.isEmpty()) throw expired();
    long issuedAt = Long.parseLong(session.get("issuedAt").toString());
    // 记住登录使用固定 7 天期限；普通会话闲置 30 分钟过期。
    // 旧 Hash 没有 rememberMe 字段时按普通会话处理，保持已有登录规则。
    boolean rememberMe = "true".equals(session.get("rememberMe"));
    long remaining = 7 * 86400 - (Instant.now().getEpochSecond() - issuedAt);
    long seconds = rememberMe ? remaining : Math.min(1800, remaining);
    if (seconds <= 0) {
      redis.delete(key);
      throw expired();
    }
    // 每次读取权威用户状态，禁用或 auth_version 变化后旧会话立即拒绝。
    User user = users.selectById(Long.parseLong(session.get("userId").toString()));
    if (
      user == null ||
      user.status != 1 ||
      !user.authVersion.toString().equals(session.get("authVersion"))
    ) {
      redis.delete(key);
      throw expired();
    }
    if (
      !Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod()) &&
      !Objects.equals(session.get("csrf"), request.getHeader("X-CSRF-Token"))
    ) {
      throw new ApiException(403, "CSRF_INVALID", "请求校验失败，请刷新后重试");
    }
    Long renewed = redis.execute(
      RENEW_SESSION,
      List.of(key, prefix + "auth:user:sessions:" + user.id),
      Long.toString(seconds),
      prefix + "auth:session:"
    );
    if (!Long.valueOf(1).equals(renewed)) throw expired();
    // 两个 Cookie 与 Redis TTL 同步；访问不会把固定的 7 天截止时间向后延长。
    cookie(response, "rh_session", rawToken, true, (int) seconds);
    cookie(response, "rh_csrf", session.get("csrf").toString(), false, (int) seconds);
    // 把认证结果挂到本次request；Controller调用current时不需要重新信任客户端用户ID。
    request.setAttribute("currentUser", user);
    return user;
  }

  /**
   * 构造状态/身份失效错误，阻止继续使用过期信息。
   */
  private ApiException expired() {
    return new ApiException(401, "UNAUTHORIZED", "登录已过期");
  }

  /**
   * 取本次请求已经认证的用户；没有有效身份时直接拒绝。
   */
  public User current(HttpServletRequest request) {
    User user = (User) request.getAttribute("currentUser");
    if (user == null) throw expired();
    return user;
  }

  // 长连接不能只在建立时鉴权；退出、禁用、改密或会话过期后及时停止推送。
  /**
   * 持续检查长连接所属会话及用户状态；建立连接时认证成功不代表可以永久推送。
   */
  public boolean streamAuthorized(String sessionHash, long userId, long version) {
    Map<Object, Object> session = redis
      .opsForHash()
      .entries(prefix + "auth:session:" + sessionHash);
    if (
      !Long.toString(userId).equals(session.get("userId")) ||
      !Long.toString(version).equals(session.get("authVersion"))
    ) return false;
    Object issued = session.get("issuedAt");
    if (
      issued == null ||
      Instant.now().getEpochSecond() - Long.parseLong(issued.toString()) >= 7 * 86400
    ) return false;
    return (
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM app_user WHERE id=? AND status=1 AND auth_version=?",
        Integer.class,
        userId,
        version
      ) == 1
    );
  }

  /**
   * 检查管理员身份，供管理操作复用权限边界。
   */
  public User admin(HttpServletRequest request) {
    User user = current(request);
    if (user.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    return user;
  }

  /**
   * 删除当前会话、清理浏览器 Cookie，并记录退出审计。
   */
  public void logout(HttpServletRequest request, HttpServletResponse response) {
    String rawToken = cookieValue(request, "rh_session");
    if (rawToken != null) {
      String tokenHash = hash(rawToken);
      String key = prefix + "auth:session:" + tokenHash;
      Object userId = redis.opsForHash().get(key, "userId");
      redis.delete(key);
      if (userId != null) redis
        .opsForSet()
        .remove(prefix + "auth:user:sessions:" + userId, tokenHash);
    }
    cookie(response, "rh_session", "", true, 0);
    cookie(response, "rh_csrf", "", false, 0);
    audit(
      current(request).id,
      "LOGOUT",
      current(request).id,
      String.valueOf(request.getAttribute("requestId"))
    );
  }

  /**
   * 撤销指定用户的已有会话，使改密或停用后旧登录状态失效。
   */
  public void revoke(Long userId) {
    String set = prefix + "auth:user:sessions:" + userId;
    Set<String> tokens = redis.opsForSet().members(set);
    if (tokens != null) for (String token : tokens) redis.delete(prefix + "auth:session:" + token);
    redis.delete(set);
  }

  /**
   * 记录操作者、动作和请求标识，供操作追踪；与普通调试日志用途不同。
   */
  public void audit(Long actor, String action, Long target, String requestId) {
    jdbc.update(
      "INSERT INTO audit_log(actor_id,action,target_user_id,request_id) VALUES(?,?,?,?)",
      actor,
      action,
      target,
      requestId
    );
  }
}
