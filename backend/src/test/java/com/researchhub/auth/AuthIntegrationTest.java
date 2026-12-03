package com.researchhub.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.researchhub.user.User;
import com.researchhub.user.UserMapper;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** 使用真实 researchhub / Redis DB 6，邮件替身只用于获取本次随机验证码。 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "management.health.mail.enabled=false")
class AuthIntegrationTest {
  static final String PREFIX = "researchhub:test:" + UUID.randomUUID() + ":";

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    registry.add("app.redis-prefix", () -> PREFIX);
  }

  @Autowired TestRestTemplate http;
  @Autowired StringRedisTemplate redis;
  @Autowired UserMapper users;
  @Autowired JdbcTemplate jdbc;
  @MockitoBean JavaMailSender mail;
  final List<Long> createdUsers = new java.util.concurrent.CopyOnWriteArrayList<>();

  class Client {
    final Map<String, String> cookies = new HashMap<>();

    ResponseEntity<Map> request(String path, HttpMethod method, Object data) {
      HttpHeaders headers = new HttpHeaders();
      headers.setContentType(MediaType.APPLICATION_JSON);
      headers.setOrigin("http://127.0.0.1:5174");
      headers.set(
          "Cookie",
          cookies.entrySet().stream()
              .map(e -> e.getKey() + "=" + e.getValue())
              .reduce((a, b) -> a + "; " + b)
              .orElse(""));
      if (cookies.containsKey("rh_csrf")) headers.set("X-CSRF-Token", cookies.get("rh_csrf"));
      ResponseEntity<Map> response =
          http.exchange(path, method, new HttpEntity<>(data, headers), Map.class);
      for (String cookie : response.getHeaders().getOrEmpty(HttpHeaders.SET_COOKIE)) {
        String[] pair = cookie.split(";", 2)[0].split("=", 2);
        cookies.put(pair[0], pair.length == 2 ? pair[1] : "");
      }
      return response;
    }

    Client() {
      request("/api/auth/csrf", HttpMethod.GET, null);
    }

    ResponseEntity<Map> login(String email, String code) {
      return login(email, code, false);
    }

    ResponseEntity<Map> login(String email, String code, boolean rememberMe) {
      var result =
          request(
              "/api/auth/login",
              HttpMethod.POST,
              Map.of("email", email, "code", code, "rememberMe", rememberMe));
      if (result.getStatusCode().value() == 200)
        createdUsers.add(((Number) result.getBody().get("id")).longValue());
      return result;
    }
  }

  String address() {
    return "m1-it-" + UUID.randomUUID() + "@example.org";
  }

  String sendCode(Client client, String address) {
    assertEquals(
        200,
        client
            .request("/api/auth/code", HttpMethod.POST, Map.of("email", address))
            .getStatusCode()
            .value());
    ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
    verify(mail, atLeastOnce()).send(captor.capture());
    return captor.getValue().getText().replaceAll("\\D", "").substring(0, 6);
  }

  Long login(Client client) {
    String email = address();
    var result = client.login(email, sendCode(client, email));
    assertEquals(200, result.getStatusCode().value());
    return ((Number) result.getBody().get("id")).longValue();
  }

  void makeAdmin(Long id) {
    jdbc.update("UPDATE app_user SET role=1 WHERE id=?", id);
  }

  @AfterEach
  void cleanup() {
    // 仅清理随机测试前缀和明确记录的测试用户，禁止清库或通配业务数据。
    Set<String> keys = redis.keys(PREFIX + "*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
    for (Long id : new HashSet<>(createdUsers)) {
      jdbc.update("DELETE FROM audit_log WHERE target_user_id=? OR actor_id=?", id, id);
      users.deleteById(id);
    }
  }

  @Test
  void registerDefaultsToUserAndLogoutRevokesSession() {
    Client c = new Client();
    String email = address(), code = sendCode(c, email);
    var forged =
        c.request(
            "/api/auth/login", HttpMethod.POST, Map.of("email", email, "code", code, "role", 1));
    assertEquals(400, forged.getStatusCode().value());
    var result = c.login(email, code);
    assertEquals("USER", result.getBody().get("role"));
    assertEquals("", result.getBody().get("nickname"));
    assertEquals(400, c.login(email, code).getStatusCode().value());
    assertEquals(403, c.request("/api/admin/users", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(200, c.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(
        200, c.request("/api/auth/logout", HttpMethod.POST, Map.of()).getStatusCode().value());
    assertEquals(401, c.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
  }

  @Test
  void expiredAndWrongCodesAreRejectedWithoutAccountDisclosure() throws Exception {
    Client c = new Client();
    String email = address(), code = sendCode(c, email);
    String key = PREFIX + "auth:code:" + AuthService.hash(email);
    assertTrue(redis.getExpire(key) > 290);
    redis.expire(key, Duration.ofMillis(1));
    Thread.sleep(20);
    assertEquals(400, c.login(email, code).getStatusCode().value());
    assertEquals(400, c.login(address(), "123456").getStatusCode().value());
  }

  @Test
  void fiveWrongAttemptsConsumeCodeAndSendingHasCooldown() {
    Client c = new Client();
    String email = address(), code = sendCode(c, email);
    assertEquals(
        429,
        c.request("/api/auth/code", HttpMethod.POST, Map.of("email", email))
            .getStatusCode()
            .value());
    String wrong = code.equals("000000") ? "111111" : "000000";
    for (int i = 0; i < 5; i++) assertEquals(400, c.login(email, wrong).getStatusCode().value());
    assertEquals(400, c.login(email, code).getStatusCode().value());
  }

  @Test
  void codeIsConsumedOnlyOnceUnderConcurrency() throws Exception {
    Client a = new Client(), b = new Client();
    String email = address(), code = sendCode(a, email);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      var first = pool.submit(() -> a.login(email, code));
      var second = pool.submit(() -> b.login(email, code));
      var statuses =
          List.of(first.get().getStatusCode().value(), second.get().getStatusCode().value());
      assertTrue(statuses.contains(200));
      assertTrue(statuses.contains(400));
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void adminCanDisableAllSessionsAndCannotDisableAdmin() {
    Client admin = new Client();
    Long adminId = login(admin);
    makeAdmin(adminId);
    Client user = new Client();
    Long id = login(user);
    // 为同一用户创建第二个真实登录会话。
    User u = users.selectById(id);
    redis.delete(PREFIX + "rate:code:cooldown:" + AuthService.hash(u.email));
    Client second = new Client();
    assertEquals(200, second.login(u.email, sendCode(second, u.email)).getStatusCode().value());
    assertEquals(
        200, admin.request("/api/admin/users", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(
        200,
        admin
            .request(
                "/api/admin/users/" + id + "/status", HttpMethod.PATCH, Map.of("enabled", false))
            .getStatusCode()
            .value());
    assertEquals(401, user.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(401, second.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(0, redis.opsForSet().size(PREFIX + "auth:user:sessions:" + id));
    assertEquals(
        200,
        admin
            .request(
                "/api/admin/users/" + id + "/status", HttpMethod.PATCH, Map.of("enabled", true))
            .getStatusCode()
            .value());
    assertEquals(401, user.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(
        403,
        admin
            .request(
                "/api/admin/users/" + adminId + "/status",
                HttpMethod.PATCH,
                Map.of("enabled", false))
            .getStatusCode()
            .value());
    assertEquals(
        1,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE action='USER_DISABLE' AND target_user_id=?",
            Integer.class,
            id));
  }

  @Test
  void csrfAndOriginAreRequiredBeforeLoginAndAfterLogin() {
    var missing = http.postForEntity("/api/auth/code", Map.of("email", address()), Map.class);
    assertEquals(403, missing.getStatusCode().value());
    assertNotNull(missing.getBody().get("requestId"));
    Client c = new Client();
    login(c);
    c.cookies.put("rh_csrf", "forged");
    assertEquals(
        403, c.request("/api/auth/logout", HttpMethod.POST, Map.of()).getStatusCode().value());
  }

  @Test
  void idleTtlAndCookieRenewButAbsoluteDeadlineCannotBeExtended() {
    Client c = new Client();
    Long id = login(c);
    String key = PREFIX + "auth:session:" + AuthService.hash(c.cookies.get("rh_session"));
    String set = PREFIX + "auth:user:sessions:" + id;
    redis.opsForSet().add(set, "expired-member");
    redis.expire(key, Duration.ofSeconds(10));
    var result = c.request("/api/me", HttpMethod.GET, null);
    assertEquals(200, result.getStatusCode().value());
    assertTrue(redis.getExpire(key) > 1790);
    assertTrue(result.getHeaders().getFirst("Set-Cookie").contains("Max-Age=1800"));
    assertFalse(redis.opsForSet().isMember(set, "expired-member"));
    redis
        .opsForHash()
        .put(
            key,
            "issuedAt",
            Long.toString(java.time.Instant.now().getEpochSecond() - 7 * 86400 + 90));
    c.request("/api/me", HttpMethod.GET, null);
    assertTrue(redis.getExpire(key) <= 90);
    redis
        .opsForHash()
        .put(
            key,
            "issuedAt",
            Long.toString(java.time.Instant.now().getEpochSecond() - 7 * 86400 - 1));
    assertEquals(401, c.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
  }

  ResponseEntity<Map> passwordLogin(Client client, String email, String password) {
    return passwordLogin(client, email, password, false);
  }

  ResponseEntity<Map> passwordLogin(
      Client client, String email, String password, boolean rememberMe) {
    return client.request(
        "/api/auth/login",
        HttpMethod.POST,
        Map.of(
            "email", email, "method", "PASSWORD", "password", password, "rememberMe", rememberMe));
  }

  @Test
  void codeLoginCanSetPasswordThenLoginWithPassword() {
    Client c = new Client();
    Long id = login(c);
    String email = users.selectById(id).email;
    assertEquals(false, c.request("/api/me", HttpMethod.GET, null).getBody().get("hasPassword"));
    assertEquals(
        200,
        c.request("/api/me/password", HttpMethod.PUT, Map.of("newPassword", "test-secret-123"))
            .getStatusCode()
            .value());
    assertEquals(401, c.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    User stored = users.selectById(id);
    assertTrue(stored.passwordHash.startsWith("$2"));
    assertNotEquals("test-secret-123", stored.passwordHash);
    Client fresh = new Client();
    var result = passwordLogin(fresh, email, "test-secret-123");
    assertEquals(200, result.getStatusCode().value());
    assertEquals(true, result.getBody().get("hasPassword"));
    assertFalse(result.getBody().containsKey("passwordHash"));
    assertFalse(result.getBody().containsKey("password"));
  }

  @Test
  void passwordChangeRequiresCurrentPasswordAndRevokesEverySession() {
    Client c = new Client();
    Long id = login(c);
    String email = users.selectById(id).email;
    c.request("/api/me/password", HttpMethod.PUT, Map.of("newPassword", "old-secret-123"));
    Client a = new Client(), b = new Client();
    assertEquals(200, passwordLogin(a, email, "old-secret-123", true).getStatusCode().value());
    assertEquals(200, passwordLogin(b, email, "old-secret-123", true).getStatusCode().value());
    assertEquals(
        400,
        a.request(
                "/api/me/password",
                HttpMethod.PUT,
                Map.of("currentPassword", "wrong-secret", "newPassword", "new-secret-123"))
            .getStatusCode()
            .value());
    assertEquals(
        400,
        a.request(
                "/api/me/password",
                HttpMethod.PUT,
                Map.of("currentPassword", "old-secret-123", "newPassword", "abc"))
            .getStatusCode()
            .value());
    assertEquals(
        200,
        a.request(
                "/api/me/password",
                HttpMethod.PUT,
                Map.of("currentPassword", "old-secret-123", "newPassword", "new-secret-123"))
            .getStatusCode()
            .value());
    assertEquals(401, a.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(401, b.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    Client fresh = new Client();
    assertEquals(400, passwordLogin(fresh, email, "old-secret-123").getStatusCode().value());
    assertEquals(200, passwordLogin(fresh, email, "new-secret-123").getStatusCode().value());
  }

  @Test
  void passwordLoginNeverRegistersOrLeaksAccountStatusAndRejectsPhone() {
    Client c = new Client();
    String unknown = address();
    long total = users.selectCount(null);
    var missing = passwordLogin(c, unknown, "wrong-secret-123");
    assertEquals(400, missing.getStatusCode().value());
    assertEquals(total, users.selectCount(null));
    assertEquals(400, passwordLogin(c, "13900000000", "wrong-secret-123").getStatusCode().value());
    Long id = login(c);
    User u = users.selectById(id);
    c.request("/api/me/password", HttpMethod.PUT, Map.of("newPassword", "test-secret-123"));
    jdbc.update("UPDATE app_user SET status=0 WHERE id=?", id);
    var disabled = passwordLogin(new Client(), u.email, "test-secret-123");
    assertEquals(missing.getStatusCode(), disabled.getStatusCode());
    assertEquals(missing.getBody().get("message"), disabled.getBody().get("message"));
  }

  @Test
  void passwordAttemptsUseSharedRateLimits() {
    Client c = new Client();
    String email = address();
    redis
        .opsForValue()
        .set(PREFIX + "rate:login:email:" + AuthService.hash(email), "10", Duration.ofMinutes(15));
    assertEquals(429, passwordLogin(c, email, "wrong-secret-123").getStatusCode().value());
  }

  String sessionKey(Client client) {
    return PREFIX + "auth:session:" + AuthService.hash(client.cookies.get("rh_session"));
  }

  @Test
  void rememberCodeLoginSurvivesIdleAndKeepsFixedSevenDayDeadline() {
    Client client = new Client();
    String email = address();
    var response = client.login(email, sendCode(client, email), true);
    assertEquals(200, response.getStatusCode().value());
    String key = sessionKey(client);
    assertEquals("true", redis.opsForHash().get(key, "rememberMe"));
    assertTrue(redis.getExpire(key) > 604790);
    assertEquals(
        2,
        response.getHeaders().getOrEmpty("Set-Cookie").stream()
            .filter(c -> c.contains("Max-Age=604800"))
            .count());
    long original = Long.parseLong(redis.opsForHash().get(key, "issuedAt").toString());
    // 模拟一小时未访问，仍应有效；再次访问不得延长到新的七天。
    redis.opsForHash().put(key, "issuedAt", Long.toString(original - 3600));
    var renewed = client.request("/api/me", HttpMethod.GET, null);
    assertEquals(200, renewed.getStatusCode().value());
    assertTrue(redis.getExpire(key) <= 601200);
    assertTrue(redis.getExpire(key) > 601190);
    redis.opsForHash().put(key, "issuedAt", Long.toString(original - 7 * 86400 + 60));
    client.request("/api/me", HttpMethod.GET, null);
    assertTrue(redis.getExpire(key) <= 60);
    redis.opsForHash().put(key, "issuedAt", Long.toString(original - 7 * 86400 - 1));
    assertEquals(401, client.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
  }

  @Test
  void passwordLoginSupportsBothDurationsAndRememberedLogoutRevokesToken() {
    Client setup = new Client();
    Long id = login(setup);
    String email = users.selectById(id).email;
    setup.request("/api/me/password", HttpMethod.PUT, Map.of("newPassword", "remember-secret"));
    Client normal = new Client();
    var shortLogin = passwordLogin(normal, email, "remember-secret", false);
    assertEquals(200, shortLogin.getStatusCode().value());
    assertTrue(redis.getExpire(sessionKey(normal)) <= 1800);
    assertEquals("false", redis.opsForHash().get(sessionKey(normal), "rememberMe"));
    assertTrue(shortLogin.getHeaders().getFirst("Set-Cookie").contains("Max-Age=1800"));
    Client remembered = new Client();
    assertEquals(
        200, passwordLogin(remembered, email, "remember-secret", true).getStatusCode().value());
    String key = sessionKey(remembered);
    assertTrue(redis.getExpire(key) > 604790);
    Map<String, String> previous = new HashMap<>(remembered.cookies);
    assertEquals(
        200,
        remembered.request("/api/auth/logout", HttpMethod.POST, Map.of()).getStatusCode().value());
    assertFalse(redis.hasKey(key));
    remembered.cookies.clear();
    remembered.cookies.putAll(previous);
    assertEquals(401, remembered.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
  }

  @Test
  void adminDisableRevokesRememberedSession() {
    Client admin = new Client();
    Long adminId = login(admin);
    makeAdmin(adminId);
    Client user = new Client();
    String email = address();
    var login = user.login(email, sendCode(user, email), true);
    Long id = ((Number) login.getBody().get("id")).longValue();
    String key = sessionKey(user);
    assertTrue(redis.getExpire(key) > 604790);
    assertEquals(
        200,
        admin
            .request(
                "/api/admin/users/" + id + "/status", HttpMethod.PATCH, Map.of("enabled", false))
            .getStatusCode()
            .value());
    assertFalse(redis.hasKey(key));
    assertEquals(401, user.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
  }

  @Test
  void nicknameUpdatesAndClearsWithoutRevokingLogin() {
    Client client = new Client();
    Long id = login(client);
    String token = client.cookies.get("rh_session");
    long version = users.selectById(id).authVersion;
    var updated = client.request("/api/me", HttpMethod.PATCH, Map.of("nickname", "  科研小伙伴  "));
    assertEquals(200, updated.getStatusCode().value());
    assertEquals("科研小伙伴", updated.getBody().get("nickname"));
    assertEquals(
        "科研小伙伴", client.request("/api/me", HttpMethod.GET, null).getBody().get("nickname"));
    assertEquals(token, client.cookies.get("rh_session"));
    assertEquals(version, users.selectById(id).authVersion);
    assertEquals(
        200,
        client
            .request("/api/me", HttpMethod.PATCH, Map.of("nickname", "科研小伙伴"))
            .getStatusCode()
            .value());
    var cleared = client.request("/api/me", HttpMethod.PATCH, Map.of("nickname", " \u3000\u00a0 "));
    assertEquals(200, cleared.getStatusCode().value());
    assertEquals("", cleared.getBody().get("nickname"));
    assertEquals("", users.selectById(id).nickname);
    assertEquals(200, client.request("/api/me", HttpMethod.GET, null).getStatusCode().value());
    assertEquals(
        3,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE actor_id=? AND action='PROFILE_UPDATE'",
            Integer.class,
            id));
  }

  @Test
  void nicknameEndpointRejectsInvalidInputAndCannotEditAnotherUserOrRole() {
    Client client = new Client();
    Long id = login(client);
    Client other = new Client();
    Long otherId = login(other);
    for (Object body :
        List.of(
            Map.of(),
            Collections.singletonMap("nickname", null),
            Map.of("nickname", "x".repeat(41)),
            Map.of("nickname", "bad\nname"),
            Map.of("nickname", "new", "role", 1),
            Map.of("nickname", "new", "id", otherId),
            Map.of("nickname", "new", "email", "forged@example.org"))) {
      assertEquals(400, client.request("/api/me", HttpMethod.PATCH, body).getStatusCode().value());
    }
    assertEquals(0, users.selectById(id).role);
    assertEquals("", users.selectById(id).nickname);
    assertEquals("", users.selectById(otherId).nickname);
    assertEquals(
        401,
        new Client()
            .request("/api/me", HttpMethod.PATCH, Map.of("nickname", "anonymous"))
            .getStatusCode()
            .value());
  }
}
