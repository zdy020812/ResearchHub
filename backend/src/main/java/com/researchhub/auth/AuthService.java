package com.researchhub.auth;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.researchhub.common.ApiException;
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
import com.researchhub.settings.VerificationMailSender;
import org.springframework.stereotype.Service;

@Service
public class AuthService {
  private static final Pattern EMAIL =
      Pattern.compile("^[^@\\s]{1,64}@[^@\\s]{1,180}\\.[^@\\s]{2,}$");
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

  public AuthService(
      StringRedisTemplate redis,
      UserMapper users,
      JdbcTemplate jdbc,
      VerificationMailSender mail,
      Passwords passwords,
      @Value("${app.redis-prefix}") String prefix,
      @Value("${app.cookie-secure:false}") boolean secure,
      @Value("${app.mail-from}") String mailFrom) {
    this.redis = redis;
    this.users = users;
    this.jdbc = jdbc;
    this.mail = mail;
    this.passwords = passwords;
    this.prefix = prefix;
    this.secure = secure;
    this.mailFrom = mailFrom;
  }

  private static DefaultRedisScript<Long> script(String name) {
    DefaultRedisScript<Long> script = new DefaultRedisScript<>();
    script.setLocation(new ClassPathResource("redis/" + name + ".lua"));
    script.setResultType(Long.class);
    return script;
  }

  public static String hash(String value) {
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public static String normalizeEmail(String raw) {
    String email = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    if (email.length() > 254 || !EMAIL.matcher(email).matches()) {
      throw new ApiException(400, "BAD_EMAIL", "邮箱格式无效");
    }
    return email;
  }

  private String token() {
    byte[] bytes = new byte[32];
    random.nextBytes(bytes);
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
  }

  private void limit(String key, int max, Duration window) {
    Long count = redis.execute(RATE, List.of(prefix + key), Long.toString(window.toSeconds()));
    if (count == null || count > max) throw new ApiException(429, "RATE_LIMIT", "操作过于频繁，请稍后再试");
  }

  public void sendCode(String raw, String ip) {
    String email = normalizeEmail(raw);
    String emailHash = hash(email);
    limit("rate:code:ip:" + hash(ip), 20, Duration.ofHours(1));
    limit("rate:code:email:" + emailHash, 10, Duration.ofHours(1));
    // SET NX + TTL 让多个实例共享 60 秒发送间隔。
    String cooldownKey = prefix + "rate:code:cooldown:" + emailHash;
    if (!Boolean.TRUE.equals(
        redis.opsForValue().setIfAbsent(cooldownKey, "1", Duration.ofSeconds(60)))) {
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

  public User login(
      String raw, String code, String ip, boolean rememberMe, HttpServletResponse response) {
    String email = normalizeEmail(raw);
    String emailHash = hash(email);
    limit("rate:login:ip:" + hash(ip), 30, Duration.ofHours(1));
    limit("rate:login:email:" + emailHash, 10, Duration.ofMinutes(15));
    if (code == null || !code.matches("\\d{6}")) throw invalidCode();
    // Lua 原子比较并删除摘要，并限制每个验证码最多尝试 5 次。
    Long ok =
        redis.execute(
            CONSUME,
            List.of(prefix + "auth:code:" + emailHash, prefix + "auth:attempts:" + emailHash),
            hash(email + ":" + code));
    if (!Long.valueOf(1).equals(ok)) throw invalidCode();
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

  private User createSession(User user, boolean rememberMe, HttpServletResponse response) {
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
        Integer.toString(ttl));
    cookie(response, "rh_session", rawToken, true, ttl);
    cookie(response, "rh_csrf", csrf, false, ttl);
    audit(user.id, "LOGIN", user.id, null);
    return user;
  }

  private User find(String email) {
    return users.selectOne(new QueryWrapper<User>().eq("email", email));
  }

  public User loginPassword(
      String raw, String password, String ip, boolean rememberMe, HttpServletResponse response) {
    String email = normalizeEmail(raw);
    // 两种登录方式共用尝试频控，避免切换登录方式绕过 IP 与账号限制。
    limit("rate:login:ip:" + hash(ip), 30, Duration.ofHours(1));
    limit("rate:login:email:" + hash(email), 10, Duration.ofMinutes(15));
    User user = find(email);
    boolean matches = passwords.matches(password, user == null ? null : user.passwordHash);
    if (!matches || user == null || user.status != 1) {
      throw new ApiException(400, "BAD_CREDENTIALS", "账号或密码错误");
    }
    return createSession(user, rememberMe, response);
  }

  @org.springframework.transaction.annotation.Transactional
  public User updateNickname(User actor, String raw, String requestId) {
    // 昵称只影响展示；空白表示未设置，不影响登录凭据和其他设备的登录状态。
    String nickname =
        raw.replaceAll("^[\\p{javaWhitespace}\\p{Zs}]+|[\\p{javaWhitespace}\\p{Zs}]+$", "");
    if (nickname.codePoints().anyMatch(Character::isISOControl))
      throw new ApiException(400, "BAD_NICKNAME", "昵称不能包含换行等控制字符");
    // 只更新当前用户的昵称，避免把请求中的角色、状态等字段带入更新。
    int updated =
        users.update(
            null,
            new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<User>()
                .eq("id", actor.id)
                .eq("status", 1)
                .eq("auth_version", actor.authVersion)
                .set("nickname", nickname));
    if (updated != 1) throw expired();
    audit(actor.id, "PROFILE_UPDATE", actor.id, requestId);
    return users.selectById(actor.id);
  }

  @org.springframework.transaction.annotation.Transactional
  public void changePassword(
      User actor, String currentPassword, String newPassword, String requestId) {
    User user = users.selectOne(new QueryWrapper<User>().eq("id", actor.id).last("FOR UPDATE"));
    if (user == null || user.status != 1 || !user.authVersion.equals(actor.authVersion))
      throw expired();
    if (user.passwordHash != null && !passwords.matches(currentPassword, user.passwordHash)) {
      throw new ApiException(400, "BAD_CREDENTIALS", "当前密码错误");
    }
    user.passwordHash = passwords.encode(newPassword);
    user.authVersion++;
    users.updateById(user);
    audit(user.id, "PASSWORD_CHANGE", user.id, requestId);
    // 密码变更后撤销所有旧会话，防止原有登录状态继续使用。
    revoke(user.id);
  }

  private ApiException invalidCode() {
    // 未注册、禁用、错误和过期场景采用一致消息，避免枚举账户状态。
    return new ApiException(400, "BAD_CODE", "验证码无效或已过期");
  }

  public void csrf(HttpServletRequest request, HttpServletResponse response) {
    String existing = cookieValue(request, "rh_csrf");
    cookie(response, "rh_csrf", existing == null ? token() : existing, false, 1800);
  }

  private void cookie(
      HttpServletResponse response, String name, String value, boolean httpOnly, int age) {
    response.addHeader(
        "Set-Cookie",
        ResponseCookie.from(name, value)
            .path("/")
            .maxAge(age)
            .sameSite("Lax")
            .httpOnly(httpOnly)
            .secure(secure)
            .build()
            .toString());
  }

  public static String cookieValue(HttpServletRequest request, String name) {
    if (request.getCookies() != null) {
      for (Cookie cookie : request.getCookies())
        if (name.equals(cookie.getName())) return cookie.getValue();
    }
    return null;
  }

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
    if (user == null
        || user.status != 1
        || !user.authVersion.toString().equals(session.get("authVersion"))) {
      redis.delete(key);
      throw expired();
    }
    if (!Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod())
        && !Objects.equals(session.get("csrf"), request.getHeader("X-CSRF-Token"))) {
      throw new ApiException(403, "CSRF_INVALID", "请求校验失败，请刷新后重试");
    }
    Long renewed =
        redis.execute(
            RENEW_SESSION,
            List.of(key, prefix + "auth:user:sessions:" + user.id),
            Long.toString(seconds),
            prefix + "auth:session:");
    if (!Long.valueOf(1).equals(renewed)) throw expired();
    // 两个 Cookie 与 Redis TTL 同步；访问不会把固定的 7 天截止时间向后延长。
    cookie(response, "rh_session", rawToken, true, (int) seconds);
    cookie(response, "rh_csrf", session.get("csrf").toString(), false, (int) seconds);
    request.setAttribute("currentUser", user);
    return user;
  }

  private ApiException expired() {
    return new ApiException(401, "UNAUTHORIZED", "登录已过期");
  }

  public User current(HttpServletRequest request) {
    User user = (User) request.getAttribute("currentUser");
    if (user == null) throw expired();
    return user;
  }

  // 长连接不能只在建立时鉴权；退出、禁用、改密或会话过期后及时停止推送。
  public boolean streamAuthorized(String sessionHash,long userId,long version) {
    Map<Object,Object> session=redis.opsForHash().entries(prefix+"auth:session:"+sessionHash);
    if(!Long.toString(userId).equals(session.get("userId"))||!Long.toString(version).equals(session.get("authVersion")))return false;
    Object issued=session.get("issuedAt");
    if(issued==null||Instant.now().getEpochSecond()-Long.parseLong(issued.toString())>=7*86400)return false;
    return jdbc.queryForObject("SELECT COUNT(*) FROM app_user WHERE id=? AND status=1 AND auth_version=?",Integer.class,userId,version)==1;
  }

  public User admin(HttpServletRequest request) {
    User user = current(request);
    if (user.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    return user;
  }

  public void logout(HttpServletRequest request, HttpServletResponse response) {
    String rawToken = cookieValue(request, "rh_session");
    if (rawToken != null) {
      String tokenHash = hash(rawToken);
      String key = prefix + "auth:session:" + tokenHash;
      Object userId = redis.opsForHash().get(key, "userId");
      redis.delete(key);
      if (userId != null)
        redis.opsForSet().remove(prefix + "auth:user:sessions:" + userId, tokenHash);
    }
    cookie(response, "rh_session", "", true, 0);
    cookie(response, "rh_csrf", "", false, 0);
    audit(
        current(request).id,
        "LOGOUT",
        current(request).id,
        String.valueOf(request.getAttribute("requestId")));
  }

  public void revoke(Long userId) {
    String set = prefix + "auth:user:sessions:" + userId;
    Set<String> tokens = redis.opsForSet().members(set);
    if (tokens != null) for (String token : tokens) redis.delete(prefix + "auth:session:" + token);
    redis.delete(set);
  }

  public void audit(Long actor, String action, Long target, String requestId) {
    jdbc.update(
        "INSERT INTO audit_log(actor_id,action,target_user_id,request_id) VALUES(?,?,?,?)",
        actor,
        action,
        target,
        requestId);
  }
}
