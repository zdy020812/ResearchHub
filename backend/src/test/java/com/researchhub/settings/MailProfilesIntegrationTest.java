package com.researchhub.settings;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.researchhub.ai.SecretCipher;
import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.user.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.*;
import org.springframework.mail.javamail.*;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

@SpringBootTest(
  webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = {
    "app.model-master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
    "app.mail-from=no-reply@fixture.invalid",
    "management.health.mail.enabled=false",
  }
)
class MailProfilesIntegrationTest {

  static final String PREFIX = "researchhub:test:mail:" + UUID.randomUUID() + ":";

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    r.add("app.redis-prefix", () -> PREFIX);
  }

  @Autowired
  MailProfiles profiles;

  @Autowired
  AuthService auth;

  @Autowired
  Passwords passwords;

  @Autowired
  UserMapper users;

  @Autowired
  JdbcTemplate jdbc;

  @Autowired
  SecretCipher cipher;

  @Autowired
  StringRedisTemplate redis;

  @Autowired
  TestRestTemplate http;

  @MockitoBean
  SmtpTransportFactory transport;

  @MockitoBean
  JavaMailSender legacy;

  User admin, member;
  JavaMailSenderImpl sender;

  @BeforeEach
  void before() {
    admin = user(1);
    member = user(0);
    sender = mock(JavaMailSenderImpl.class);
    when(transport.create(any(), anyString())).thenReturn(sender);
  }

  User user(int role) {
    User u = new User();
    u.email = "mail-it-" + UUID.randomUUID() + "@example.org";
    u.nickname = "测试";
    u.role = role;
    u.status = 1;
    u.authVersion = 0L;
    u.passwordHash = passwords.encode("mail-fixture-password");
    users.insert(u);
    return u;
  }

  MailProfiles.Edit edit(String provider, String email, String secret, Long revision) {
    return new MailProfiles.Edit(
      "邮件测试",
      provider,
      email,
      "smtp.example.com",
      465,
      "SSL",
      secret,
      revision
    );
  }

  String save(String provider, String email, String secret) {
    return profiles.save(admin, null, edit(provider, email, secret, null), "mail-test");
  }

  void enable(String id) {
    profiles.activate(admin, id, new MailProfiles.Selection(true, 1L), "mail-test");
  }

  void send() {
    auth.sendCode(
      "recipient-" + UUID.randomUUID() + "@example.org",
      "fixture-" + UUID.randomUUID()
    );
  }

  HttpHeaders headers(User user) {
    var response = new MockHttpServletResponse();
    auth.loginPassword(
      user.email,
      "mail-fixture-password",
      "fixture-" + UUID.randomUUID(),
      false,
      response
    );
    HttpHeaders h = new HttpHeaders();
    var cookies = new ArrayList<String>();
    for (String cookie : response.getHeaders("Set-Cookie")) {
      String pair = cookie.split(";", 2)[0];
      cookies.add(pair);
      if (pair.startsWith("rh_csrf=")) h.set("X-CSRF-Token", pair.substring(8));
    }
    h.set("Cookie", String.join("; ", cookies));
    h.setOrigin("http://127.0.0.1:5174");
    h.setContentType(MediaType.APPLICATION_JSON);
    return h;
  }

  @AfterEach
  void after() {
    jdbc.update("DELETE FROM mail_selection WHERE namespace=?", PREFIX);
    jdbc.update("DELETE FROM mail_profile WHERE namespace=?", PREFIX);
    jdbc.update(
      "DELETE FROM audit_log WHERE actor_id IN (?,?) OR request_id=?",
      admin.id,
      member.id,
      "mail-bootstrap:" + AuthService.hash(PREFIX).substring(0, 16)
    );
    users.deleteById(admin.id);
    users.deleteById(member.id);
    try (
      var cursor = redis.scan(
        ScanOptions.scanOptions()
          .match(PREFIX + "*")
          .count(100)
          .build()
      )
    ) {
      var keys = new ArrayList<String>();
      cursor.forEachRemaining(keys::add);
      if (!keys.isEmpty()) redis.delete(keys);
    }
  }

  @Test
  void administratorOnlyAndSecretNeverReturned() {
    var h = headers(admin);
    String secret = "fixture-mail-authorization-private";
    var response = http.exchange(
      "/api/admin/mail-profiles",
      HttpMethod.POST,
      new HttpEntity<>(edit("NETEASE_163", "sender@163.com", secret, null), h),
      Map.class
    );
    assertEquals(200, response.getStatusCode().value());
    String id = (String) response.getBody().get("id");
    String body = http
      .exchange("/api/admin/mail-profiles", HttpMethod.GET, new HttpEntity<>(h), String.class)
      .getBody();
    assertFalse(body.contains(secret));
    assertFalse(body.contains("secret_cipher"));
    assertFalse(body.contains("authorizationCode"));
    assertTrue(body.contains("sender@163.com"));
    assertEquals(
      403,
      http
        .exchange(
          "/api/admin/mail-profiles",
          HttpMethod.GET,
          new HttpEntity<>(headers(member)),
          String.class
        )
        .getStatusCode()
        .value()
    );
    h.remove("X-CSRF-Token");
    assertEquals(
      403,
      http
        .exchange(
          "/api/admin/mail-profiles/" + id + "/activate",
          HttpMethod.POST,
          new HttpEntity<>(new MailProfiles.Selection(true, 1L), h),
          String.class
        )
        .getStatusCode()
        .value()
    );
  }

  @Test
  void verificationEmailSwitchesFromLegacyToQqThenNeteaseWithoutRestart() {
    send();
    verify(legacy).send(any(SimpleMailMessage.class));
    reset(legacy);
    String qq = save("QQ", "first@qq.com", "fixture-qq-code");
    enable(qq);
    send();
    var mail = ArgumentCaptor.forClass(SimpleMailMessage.class);
    verify(sender).send(mail.capture());
    assertEquals("first@qq.com", mail.getValue().getFrom());
    clearInvocations(sender);
    String net = save("NETEASE_163", "second@163.com", "fixture-163-code");
    enable(net);
    send();
    verify(sender).send(mail.capture());
    assertEquals("second@163.com", mail.getValue().getFrom());
    assertTrue(mail.getValue().getText().contains("验证码"));
    verifyNoInteractions(legacy);
    verify(transport).create(
      new SmtpTransportFactory.Settings("smtp.163.com", 465, "second@163.com", "SSL"),
      "fixture-163-code"
    );
    assertEquals(
      net,
      jdbc.queryForObject(
        "SELECT profile_id FROM mail_selection WHERE namespace=?",
        String.class,
        PREFIX
      )
    );
  }

  @Test
  void encryptedSecretBlankPreservationAndRevisionChecks() {
    String id = save("NETEASE_126", "sender@126.com", "fixture-authorization-secret");
    String encrypted = jdbc.queryForObject(
      "SELECT secret_cipher FROM mail_profile WHERE id=?",
      String.class,
      id
    );
    assertFalse(encrypted.contains("fixture-authorization-secret"));
    assertEquals("fixture-authorization-secret", cipher.decrypt(encrypted, "mail:" + id));
    assertThrows(ApiException.class, () -> cipher.decrypt(encrypted, "mail:wrong-id"));
    profiles.save(admin, id, edit("NETEASE_126", "sender@126.com", "", 1L), "mail-test");
    assertEquals(
      encrypted,
      jdbc.queryForObject("SELECT secret_cipher FROM mail_profile WHERE id=?", String.class, id)
    );
    assertEquals(
      "MAIL_PROFILE_CHANGED",
      assertThrows(ApiException.class, () ->
        profiles.save(admin, id, edit("NETEASE_126", "sender@126.com", "", 1L), "mail-test")
      ).code
    );
    assertEquals(
      "MAIL_SECRET_REQUIRED",
      assertThrows(ApiException.class, () ->
        profiles.save(admin, id, edit("NETEASE_126", "changed@126.com", "", 2L), "mail-test")
      ).code
    );
    assertEquals(
      "BAD_MAIL_PROVIDER",
      assertThrows(ApiException.class, () -> save("QQ", "sender@163.com", "fixture-code")).code
    );
  }

  @Test
  void failedActivationAndActiveEditKeepTheWorkingConfiguration() throws Exception {
    String qq = save("QQ", "working@qq.com", "fixture-good");
    enable(qq);
    String bad = save("NETEASE_163", "bad@163.com", "fixture-bad");
    doThrow(new MailAuthenticationException("fixture-bad must not leak"))
      .when(transport)
      .check(any(), eq("fixture-bad"));
    ApiException error = assertThrows(ApiException.class, () -> enable(bad));
    assertEquals("MAIL_CONNECTION_FAILED", error.code);
    assertFalse(error.getMessage().contains("fixture-bad"));
    assertEquals(
      qq,
      jdbc.queryForObject(
        "SELECT profile_id FROM mail_selection WHERE namespace=?",
        String.class,
        PREFIX
      )
    );
    assertThrows(ApiException.class, () ->
      profiles.save(admin, qq, edit("QQ", "working@qq.com", "fixture-bad", 1L), "mail-test")
    );
    assertEquals(
      1,
      jdbc.queryForObject("SELECT revision FROM mail_profile WHERE id=?", Integer.class, qq)
    );
    assertEquals("fixture-good", profiles.delivery().secret());
  }

  @Test
  void disablingDoesNotSilentlyFallBackAndFailedSendRemovesCode() {
    String id = save("QQ", "sender@qq.com", "fixture-code");
    enable(id);
    assertEquals(
      "MAIL_PROFILE_ACTIVE",
      assertThrows(ApiException.class, () -> profiles.delete(admin, id, 1L, "mail-test")).code
    );
    profiles.activate(admin, id, new MailProfiles.Selection(false, 1L), "mail-test");
    String email = "disabled-" + UUID.randomUUID() + "@example.org";
    assertEquals(
      "MAIL_UNAVAILABLE",
      assertThrows(ApiException.class, () -> auth.sendCode(email, "fixture-ip")).code
    );
    assertFalse(redis.hasKey(PREFIX + "auth:code:" + AuthService.hash(email)));
    assertFalse(redis.hasKey(PREFIX + "rate:code:cooldown:" + AuthService.hash(email)));
    verifyNoInteractions(legacy);
    profiles.delete(admin, id, 1L, "mail-test");
    assertEquals("DISABLED", profiles.list().get("mode"));
  }

  @Test
  void providerSendFailurePreservesRateAndVerificationCleanup() {
    String id = save("NETEASE_YEAH", "sender@yeah.net", "fixture-code");
    enable(id);
    doThrow(new MailSendException("fixture failure"))
      .when(sender)
      .send(any(SimpleMailMessage.class));
    String email = "failed-" + UUID.randomUUID() + "@example.org";
    assertThrows(ApiException.class, () -> auth.sendCode(email, "fixture-ip"));
    assertFalse(redis.hasKey(PREFIX + "auth:code:" + AuthService.hash(email)));
    assertFalse(redis.hasKey(PREFIX + "rate:code:cooldown:" + AuthService.hash(email)));
    verifyNoInteractions(legacy);
  }

  @Test
  void importIsEncryptedIdempotentAndDoesNotOverrideAnExplicitDisable() {
    profiles.importEnvironment(
      new SmtpTransportFactory.Settings("smtp.qq.com", 465, "original@qq.com", "SSL"),
      "fixture-import-code",
      "QQ"
    );
    var first = profiles.delivery();
    assertEquals("original@qq.com", first.settings().email());
    profiles.importEnvironment(
      new SmtpTransportFactory.Settings("smtp.163.com", 465, "other@163.com", "SSL"),
      "fixture-other-code",
      "NETEASE_163"
    );
    assertEquals("original@qq.com", profiles.delivery().settings().email());
    assertEquals(
      1,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM mail_profile WHERE namespace=?",
        Integer.class,
        PREFIX
      )
    );
    String id = jdbc.queryForObject(
      "SELECT profile_id FROM mail_selection WHERE namespace=?",
      String.class,
      PREFIX
    );
    profiles.activate(admin, id, new MailProfiles.Selection(false, 1L), "mail-test");
    profiles.importEnvironment(first.settings(), "fixture-import-code", "QQ");
    assertEquals("DISABLED", profiles.list().get("mode"));
  }

  @Test
  void connectionTestDoesNotSendAnEmail() throws Exception {
    String id = save("NETEASE_163", "sender@163.com", "fixture-code");
    assertTrue((Boolean) profiles.test(admin, id, 1L, "mail-test").get("ok"));
    verify(transport).check(
      new SmtpTransportFactory.Settings("smtp.163.com", 465, "sender@163.com", "SSL"),
      "fixture-code"
    );
    verifyNoInteractions(sender, legacy);
  }

  @Test
  void staleConnectionCheckCannotActivateAnEditedProfile() throws Exception {
    String old = save("QQ", "sender@qq.com", "fixture-code");
    enable(old);
    String next = save("NETEASE_163", "sender@163.com", "fixture-code");
    var started = new CountDownLatch(1);
    var proceed = new CountDownLatch(1);
    doAnswer(call -> {
      if (((SmtpTransportFactory.Settings) call.getArgument(0)).email().endsWith("@163.com")) {
        started.countDown();
        if (!proceed.await(5, TimeUnit.SECONDS)) throw new IllegalStateException();
      }
      return null;
    })
      .when(transport)
      .check(any(), anyString());
    var pool = Executors.newSingleThreadExecutor();
    try {
      var pending = pool.submit(() -> enable(next));
      assertTrue(started.await(5, TimeUnit.SECONDS));
      profiles.save(
        admin,
        next,
        edit("NETEASE_163", "sender@163.com", "fixture-new", 1L),
        "mail-test"
      );
      proceed.countDown();
      var error = assertThrows(ExecutionException.class, () -> pending.get(5, TimeUnit.SECONDS));
      assertEquals("MAIL_PROFILE_CHANGED", ((ApiException) error.getCause()).code);
      assertEquals(
        old,
        jdbc.queryForObject(
          "SELECT profile_id FROM mail_selection WHERE namespace=?",
          String.class,
          PREFIX
        )
      );
    } finally {
      proceed.countDown();
      pool.shutdownNow();
    }
  }
}
