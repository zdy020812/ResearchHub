package com.researchhub.auth;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.researchhub.user.AvatarService;
import com.researchhub.user.AvatarStorage;
import com.researchhub.user.User;
import com.researchhub.user.UserMapper;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.LinkedMultiValueMap;

/** 使用真实 researchhub / Redis DB 6，邮件替身只用于获取本次随机验证码。 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = "management.health.mail.enabled=false")
class AuthIntegrationTest {
  static final String PREFIX = "researchhub:test:" + UUID.randomUUID() + ":";
  static final Path AVATAR_ROOT = avatarRoot();

  static Path avatarRoot() {
    try {
      return Files.createTempDirectory("researchhub-avatar-test-");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry registry) {
    registry.add("app.redis-prefix", () -> PREFIX);
    registry.add("app.avatar-storage-root", () -> AVATAR_ROOT.toString());
  }

  @Autowired TestRestTemplate http;
  @Autowired StringRedisTemplate redis;
  @Autowired UserMapper users;
  @Autowired JdbcTemplate jdbc;
  @Autowired AvatarService avatars;
  @MockitoBean JavaMailSender mail;
  final List<Long> createdUsers = new java.util.concurrent.CopyOnWriteArrayList<>();

  class Client {
    final Map<String, String> cookies = new HashMap<>();

    HttpHeaders headers() {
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
      return headers;
    }

    ResponseEntity<Map> request(String path, HttpMethod method, Object data) {
      ResponseEntity<Map> response =
          http.exchange(path, method, new HttpEntity<>(data, headers()), Map.class);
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
  void cleanup() throws IOException {
    // 仅清理随机测试前缀和明确记录的测试用户，禁止清库或通配业务数据。
    Set<String> keys = redis.keys(PREFIX + "*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
    for (Long id : new HashSet<>(createdUsers)) {
      jdbc.update("DELETE FROM audit_log WHERE target_user_id=? OR actor_id=?", id, id);
      users.deleteById(id);
    }
    try (var files = Files.list(AVATAR_ROOT)) {
      for (Path file : files.toList()) Files.delete(file);
    }
  }

  @AfterAll
  static void removeAvatarTestDirectory() throws IOException {
    Files.deleteIfExists(AVATAR_ROOT);
  }

  static byte[] image(int width, int height, String format) throws IOException {
    BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
    var graphics = image.createGraphics();
    graphics.setColor(java.awt.Color.BLUE);
    graphics.fillRect(0, 0, width, height);
    graphics.dispose();
    var bytes = new ByteArrayOutputStream();
    assertTrue(ImageIO.write(image, format, bytes));
    return bytes.toByteArray();
  }

  ResponseEntity<Map> uploadAvatar(Client client, byte[] bytes, String name) {
    var form = new LinkedMultiValueMap<String, Object>();
    form.add(
        "file",
        new ByteArrayResource(bytes) {
          @Override
          public String getFilename() {
            return name;
          }
        });
    HttpHeaders headers = client.headers();
    headers.setContentType(MediaType.MULTIPART_FORM_DATA);
    return http.exchange(
        "/api/me/avatar", HttpMethod.POST, new HttpEntity<>(form, headers), Map.class);
  }

  ResponseEntity<byte[]> avatar(Client client, String url) {
    return http.exchange(url, HttpMethod.GET, new HttpEntity<>(client.headers()), byte[].class);
  }

  long avatarFiles() throws IOException {
    try (var files = Files.list(AVATAR_ROOT)) {
      return files.count();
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

  @Test
  void avatarUploadReplaceAndRemoveArePersistentAndKeepSessions() throws Exception {
    Client owner = new Client(), viewer = new Client();
    Long id = login(owner);
    login(viewer);
    String token = owner.cookies.get("rh_session");
    long version = users.selectById(id).authVersion;
    var uploaded = uploadAvatar(owner, image(800, 400, "jpeg"), "photo.jpg");
    assertEquals(200, uploaded.getStatusCode().value());
    String first = (String) uploaded.getBody().get("avatar");
    assertTrue(first.matches("/api/avatars/[a-f0-9-]{36}\\.png"));
    var content = avatar(viewer, first);
    assertEquals(200, content.getStatusCode().value());
    assertEquals(MediaType.IMAGE_PNG, content.getHeaders().getContentType());
    assertTrue(content.getHeaders().getCacheControl().contains("no-store"));
    BufferedImage thumb = ImageIO.read(new ByteArrayInputStream(content.getBody()));
    assertEquals(512, thumb.getWidth());
    assertEquals(512, thumb.getHeight());
    assertEquals(401, avatar(new Client(), first).getStatusCode().value());
    assertEquals(first, owner.request("/api/me", HttpMethod.GET, null).getBody().get("avatar"));
    String second =
        (String) uploadAvatar(owner, image(240, 400, "png"), "photo.png").getBody().get("avatar");
    assertNotEquals(first, second);
    assertEquals(404, avatar(viewer, first).getStatusCode().value());
    assertFalse(
        Files.exists(AVATAR_ROOT.resolve(first.substring(AvatarStorage.URL_PREFIX.length()))));
    assertEquals(1, avatarFiles());
    assertEquals(token, owner.cookies.get("rh_session"));
    assertEquals(version, users.selectById(id).authVersion);
    assertEquals(200, avatar(owner, second).getStatusCode().value());
    var removed = owner.request("/api/me/avatar", HttpMethod.DELETE, null);
    assertEquals(200, removed.getStatusCode().value());
    assertNull(removed.getBody().get("avatar"));
    assertNull(users.selectById(id).avatar);
    assertEquals(0, avatarFiles());
    assertEquals(404, avatar(viewer, second).getStatusCode().value());
    assertEquals(
        3,
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM audit_log WHERE actor_id=? AND action IN"
                + " ('AVATAR_UPDATE','AVATAR_REMOVE')",
            Integer.class,
            id));
  }

  @Test
  void invalidAvatarOrCsrfCannotChangeExistingProfile() throws Exception {
    Client owner = new Client(), other = new Client();
    Long id = login(owner), otherId = login(other);
    byte[] png = image(32, 64, "png");
    String existing = (String) uploadAvatar(owner, png, "photo.png").getBody().get("avatar");
    for (var file :
        List.of(
            new MockMultipartFile("file", "image.svg", "image/svg+xml", "<svg/>".getBytes()),
            new MockMultipartFile("file", "fake.jpg", "image/jpeg", "<svg/>".getBytes()),
            new MockMultipartFile("file", "broken.png", "image/png", new byte[] {1, 2, 3}),
            new MockMultipartFile("file", "empty.png", "image/png", new byte[0]),
            new MockMultipartFile(
                "file", "large.png", "image/png", new byte[5 * 1024 * 1024 + 1]))) {
      assertEquals(
          400,
          uploadAvatar(owner, file.getBytes(), file.getOriginalFilename()).getStatusCode().value());
    }
    assertEquals(401, uploadAvatar(new Client(), png, "photo.png").getStatusCode().value());
    HttpHeaders invalid = owner.headers();
    invalid.set("X-CSRF-Token", "forged");
    assertEquals(
        403,
        http.exchange(
                "/api/me/avatar", HttpMethod.DELETE, new HttpEntity<>(null, invalid), Map.class)
            .getStatusCode()
            .value());
    // 没有可操作他人的写入路径；上传表单即使夹带 id，仍只更新当前登录者。
    var form = new LinkedMultiValueMap<String, Object>();
    form.add(
        "file",
        new ByteArrayResource(png) {
          @Override
          public String getFilename() {
            return "photo.png";
          }
        });
    form.add("id", otherId.toString());
    HttpHeaders headers = owner.headers();
    headers.setContentType(MediaType.MULTIPART_FORM_DATA);
    assertEquals(
        200,
        http.exchange("/api/me/avatar", HttpMethod.POST, new HttpEntity<>(form, headers), Map.class)
            .getStatusCode()
            .value());
    assertNull(users.selectById(otherId).avatar);
    assertNotNull(users.selectById(id).avatar);
    assertNotEquals(existing, users.selectById(id).avatar);
    assertEquals(1, avatarFiles());
    jdbc.update("UPDATE app_user SET status=0 WHERE id=?", id);
    assertEquals(404, avatar(other, users.selectById(id).avatar).getStatusCode().value());
  }

  @Test
  void avatarRollbackAndConcurrentReplacementKeepOnlyCommittedImage() throws Exception {
    Client client = new Client();
    Long id = login(client);
    byte[] png = image(60, 100, "png");
    String original = (String) uploadAvatar(client, png, "photo.png").getBody().get("avatar");
    User stale = users.selectById(id);
    stale.authVersion++;
    assertThrows(
        com.researchhub.common.ApiException.class,
        () ->
            avatars.upload(
                stale, new MockMultipartFile("file", "new.png", "image/png", png), "test"));
    assertEquals(original, users.selectById(id).avatar);
    assertEquals(1, avatarFiles());
    User actor = users.selectById(id);
    var executor = Executors.newFixedThreadPool(2);
    try {
      var first =
          executor.submit(
              () ->
                  avatars.upload(
                      actor, new MockMultipartFile("file", "a.png", "image/png", png), "test-a"));
      var second =
          executor.submit(
              () ->
                  avatars.upload(
                      actor, new MockMultipartFile("file", "b.png", "image/png", png), "test-b"));
      Set<String> urls =
          Set.of(first.get(15, TimeUnit.SECONDS).avatar, second.get(15, TimeUnit.SECONDS).avatar);
      assertEquals(2, urls.size());
      assertTrue(urls.contains(users.selectById(id).avatar));
      assertEquals(1, avatarFiles());
      assertEquals(200, avatar(client, users.selectById(id).avatar).getStatusCode().value());
      assertEquals(404, avatar(client, original).getStatusCode().value());
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void largeAvatarDimensionsAreAcceptedAndDecodedWithSampling() throws Exception {
    Client client = new Client();
    login(client);
    // 以扫描行生成 4000 万像素 PNG，避免测试夹具本身分配完整大图的内存。
    var compressed = new ByteArrayOutputStream();
    byte[] row = new byte[1 + 10_000 * 3];
    for (int x = 1; x < row.length; x += 3) {
      row[x] = 0x12;
      row[x + 1] = 0x7a;
      row[x + 2] = (byte) 0xbb;
    }
    try (var deflater = new java.util.zip.DeflaterOutputStream(compressed)) {
      for (int y = 0; y < 4000; y++) deflater.write(row);
    }
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    out.write(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
    var headerBytes = new ByteArrayOutputStream();
    var header = new DataOutputStream(headerBytes);
    header.writeInt(10_000);
    header.writeInt(4000);
    header.write(new byte[] {8, 2, 0, 0, 0});
    pngChunk(out, "IHDR", headerBytes.toByteArray());
    pngChunk(out, "IDAT", compressed.toByteArray());
    pngChunk(out, "IEND", new byte[0]);
    assertTrue(bytes.size() < 5 * 1024 * 1024);
    var result = uploadAvatar(client, bytes.toByteArray(), "large-dimensions.png");
    assertEquals(200, result.getStatusCode().value());
    var response = avatar(client, (String) result.getBody().get("avatar"));
    BufferedImage thumbnail = ImageIO.read(new ByteArrayInputStream(response.getBody()));
    assertEquals(512, thumbnail.getWidth());
    assertEquals(512, thumbnail.getHeight());
    assertEquals(0xff127abb, thumbnail.getRGB(256, 256));
    assertEquals(1, avatarFiles());
    assertEquals(
        200, uploadAvatar(client, image(4097, 1, "png"), "wide.png").getStatusCode().value());
    assertEquals(
        200, uploadAvatar(client, image(1, 5000, "png"), "tall.png").getStatusCode().value());
    assertEquals(1, avatarFiles());
  }

  static void pngChunk(DataOutputStream out, String type, byte[] data) throws IOException {
    byte[] kind = type.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    out.writeInt(data.length);
    out.write(kind);
    out.write(data);
    var crc = new java.util.zip.CRC32();
    crc.update(kind);
    crc.update(data);
    out.writeInt((int) crc.getValue());
  }
}
