package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.user.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.*;

@SpringBootTest(
  webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = {
    "management.health.mail.enabled=false",
    "app.ai-maintenance-enabled=false",
    "app.ai-lease-seconds=3",
    "app.ai-worker-token=m3-test-worker-service-token-at-least-32-characters",
  }
)
class TaskIntegrationTest {

  static final String PREFIX = "researchhub:test:m3b:" + UUID.randomUUID() + ":";
  static final String TOKEN = "m3-test-worker-service-token-at-least-32-characters";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.redis-prefix", () -> PREFIX);
  }

  @Autowired
  TaskService tasks;

  @Autowired
  TaskRuntime runtime;

  @Autowired
  TaskOutbox outbox;

  @MockitoSpyBean
  TaskRepository repository;

  @Autowired
  JdbcTemplate jdbc;

  @Autowired
  StringRedisTemplate redis;

  @Autowired
  UserMapper users;

  @Autowired
  Passwords passwords;

  @Autowired
  AuthService auth;

  @Autowired
  TestRestTemplate http;

  @MockitoBean
  JavaMailSender mail;

  @MockitoBean(name = "aiTaskClock")
  Clock clock;

  @LocalServerPort
  int port;

  final List<Long> ids = new ArrayList<>();
  User owner, other, admin;
  Instant now;

  @BeforeEach
  void setup() {
    now = Instant.parse("2026-12-04T08:00:00Z");
    when(clock.instant()).thenAnswer(i -> now);
    String hash = passwords.encode("m3-test-secret");
    owner = user(0, hash);
    other = user(0, hash);
    admin = user(1, hash);
  }

  User user(int role, String hash) {
    User u = new User();
    u.email = "m3-it-" + UUID.randomUUID() + "@example.org";
    u.nickname = "";
    u.role = role;
    u.status = 1;
    u.authVersion = 0L;
    u.passwordHash = hash;
    users.insert(u);
    ids.add(u.id);
    return u;
  }

  void advance(long seconds) {
    now = now.plusSeconds(seconds);
  }

  @AfterEach
  void cleanup() {
    for (long id : ids) {
      jdbc.update(
        "DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id=?)",
        id
      );
      jdbc.update("DELETE FROM quota_ledger WHERE user_id=?", id);
      jdbc.update("DELETE FROM ai_task WHERE user_id=?", id);
      jdbc.update("DELETE FROM ai_quota_day WHERE user_id=?", id);
      jdbc.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", id, id);
      users.deleteById(id);
    }
    jdbc.update("DELETE FROM ai_runtime WHERE namespace=?", PREFIX);
    jdbc.update("DELETE FROM ai_dead_message WHERE namespace=?", PREFIX);
    try (
      var cursor = redis.scan(
        ScanOptions.scanOptions()
          .match(PREFIX + "*")
          .count(200)
          .build()
      )
    ) {
      var keys = new ArrayList<String>();
      cursor.forEachRemaining(keys::add);
      if (!keys.isEmpty()) redis.delete(keys);
    }
  }

  Input input() {
    return new Input("仅本人可见的研究任务", "private-prompt-" + owner.id, "SUCCESS", 1);
  }

  Submitted submit(User user, String key) {
    return tasks.submit(user, key, input(), "m3-test");
  }

  String submit() {
    return submit(owner, UUID.randomUUID().toString()).task().id();
  }

  Task row(String id) {
    return repository.find(id, false);
  }

  Claim claim(String id, String worker) {
    Task t = row(id);
    return tasks.claim(id, new ClaimBody(worker, t.attempt(), t.dispatchVersion()));
  }

  ProgressBody progress(Claim c, long seq, int value, String delta) {
    return new ProgressBody(
      "worker-a",
      c.runVersion(),
      c.leaseToken(),
      seq,
      value,
      "SIMULATING",
      delta
    );
  }

  FinishBody finish(Claim c, String worker, String status, boolean retry) {
    return new FinishBody(
      worker,
      c.runVersion(),
      c.leaseToken(),
      status,
      status.equals("SUCCEEDED") ? "# 模拟结果\n持久化的中文结果" : null,
      retry
    );
  }

  long ledger() {
    return jdbc.queryForObject(
      "SELECT COUNT(*) FROM quota_ledger WHERE user_id=?",
      Long.class,
      owner.id
    );
  }

  HttpHeaders headers(User user) {
    var response = new MockHttpServletResponse();
    auth.loginPassword(
      user.email,
      "m3-test-secret",
      "m3-test-" + UUID.randomUUID(),
      false,
      response
    );
    var h = new HttpHeaders();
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

  HttpHeaders worker() {
    var h = new HttpHeaders();
    h.set("X-Worker-Token", TOKEN);
    h.setContentType(MediaType.APPLICATION_JSON);
    return h;
  }

  ResponseEntity<Map> post(String path, Object body, HttpHeaders h) {
    return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, h), Map.class);
  }

  @Test
  void hundredRequestsAdmitTwentyAndPublishOnlyThroughOutbox() throws Exception {
    var pool = Executors.newFixedThreadPool(100);
    var start = new CountDownLatch(1);
    List<Future<Integer>> responses = new ArrayList<>();
    try {
      for (int i = 0; i < 100; i++) {
        String key = "distinct-" + i;
        responses.add(
          pool.submit(() -> {
            start.await();
            try {
              submit(owner, key);
              return 202;
            } catch (ApiException e) {
              return e.status;
            }
          })
        );
      }
      start.countDown();
      int accepted = 0,
        rejected = 0;
      for (var result : responses) {
        int code = result.get(90, TimeUnit.SECONDS);
        if (code == 202) accepted++;
        else if (code == 429) rejected++;
        else fail("unexpected status " + code);
      }
      assertEquals(20, accepted);
      assertEquals(80, rejected);
      assertEquals(20, ledger());
      assertEquals(
        100,
        jdbc.queryForObject("SELECT COUNT(*) FROM ai_task WHERE user_id=?", Integer.class, owner.id)
      );
      assertEquals(20, tasks.list(owner, "", 1, 50).total());
      assertEquals(0L, redis.opsForStream().size(tasks.stream()));
      outbox.publish();
      assertEquals(20L, redis.opsForStream().size(tasks.stream()));
      assertEquals(0, tasks.quota(owner).remaining());
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(90, TimeUnit.SECONDS);
    }
  }

  @Test
  void hundredSameIntentAndExpiredRedisIdempotencyStillOneTask() throws Exception {
    var pool = Executors.newFixedThreadPool(100);
    var latch = new CountDownLatch(1);
    var futures = new ArrayList<Future<Submitted>>();
    try {
      for (int i = 0; i < 100; i++) futures.add(
        pool.submit(() -> {
          latch.await();
          return submit(owner, "same-intent");
        })
      );
      latch.countDown();
      var ids = new HashSet<String>();
      for (var future : futures) ids.add(future.get(90, TimeUnit.SECONDS).task().id());
      assertEquals(1, ids.size());
      assertEquals(1, ledger());
      redis.delete(tasks.idemKey(owner.id, "same-intent"));
      assertEquals(ids.iterator().next(), submit(owner, "same-intent").task().id());
      ApiException conflict = assertThrows(ApiException.class, () ->
        tasks.submit(owner, "same-intent", new Input("changed", "changed", "SUCCESS", 1), "test")
      );
      assertEquals(409, conflict.status);
      assertNotEquals(ids.iterator().next(), submit(other, "same-intent").task().id());
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(90, TimeUnit.SECONDS);
    }
  }

  @Test
  void durableCreatedAndRedisReservationSurviveSqlFailure() {
    doThrow(new DataIntegrityViolationException("injected after Redis debit"))
      .doCallRealMethod()
      .when(repository)
      .debit(anyString(), anyLong(), any(), eq("DAILY_TASK"));
    assertEquals(
      503,
      assertThrows(ApiException.class, () -> submit(owner, "cross-store-failure")).status
    );
    Task intent = repository.intent(owner.id, "cross-store-failure");
    assertEquals("CREATED", intent.status());
    assertEquals(0, ledger());
    assertEquals(intent.id(), redis.opsForValue().get(runtime.reservation(intent.id())));
    assertEquals(19, tasks.quota(owner).remaining());
    tasks.maintain();
    assertEquals("QUEUED", row(intent.id()).status());
    assertEquals(1, ledger());
    assertEquals(intent.id(), submit(owner, "cross-store-failure").task().id());
    assertEquals(19, tasks.quota(owner).remaining());
  }

  @Test
  void intentBeforeRedisAndCancellationBeforeConfirmationAreRecoverable() {
    String id = UUID.randomUUID().toString();
    runtime.transaction(() -> {
      repository.insert(
        id,
        owner.id,
        "before-redis",
        AuthService.hash(repository.encode(input())),
        input(),
        runtime.day(),
        3
      );
      return null;
    });
    tasks.maintain();
    assertTrue(row(id).admitted());
    assertEquals(1, ledger());
    doThrow(new DataIntegrityViolationException("injected"))
      .doCallRealMethod()
      .when(repository)
      .debit(anyString(), anyLong(), any(), eq("DAILY_TASK"));
    assertThrows(ApiException.class, () -> submit(owner, "cancel-before-confirm"));
    Task pending = repository.intent(owner.id, "cancel-before-confirm");
    tasks.cancel(owner, pending.id(), "test");
    assertEquals("CANCELLED", row(pending.id()).status());
    assertFalse(row(pending.id()).admitted());
    assertEquals(19, tasks.quota(owner).remaining());
    assertEquals(1, ledger());
  }

  @Test
  void outboxRetryAfterXaddDoesNotDuplicateQueueMessage() {
    String id = submit();
    String trigger = "rh_m3b_" + UUID.randomUUID().toString().replace("-", "");
    try {
      jdbc.execute(
        "CREATE TRIGGER " +
          trigger +
          " BEFORE UPDATE ON ai_outbox FOR EACH ROW BEGIN IF OLD.namespace='" +
          PREFIX +
          "' AND OLD.kind='TASK' AND NEW.status='SENT' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='injected mark-sent failure'; END IF; END"
      );
      outbox.publish();
      assertEquals(1L, redis.opsForStream().size(tasks.stream()));
      assertEquals(
        1,
        jdbc.queryForObject(
          "SELECT COUNT(*) FROM ai_outbox WHERE task_id=? AND kind='TASK' AND status='PENDING'",
          Integer.class,
          id
        )
      );
    } finally {
      jdbc.execute("DROP TRIGGER IF EXISTS " + trigger);
    }
    advance(3);
    outbox.publish();
    assertEquals(1L, redis.opsForStream().size(tasks.stream()));
    assertEquals(1, ledger());
  }

  @Test
  void globalAndUserSlotsDeferDurablyWithoutSpendingAttempts() {
    String a = submit(),
      b = submit(),
      c = submit();
    String d = submit(other, "other-one").task().id(),
      e = submit(other, "other-two").task().id();
    Claim ca = claim(a, "worker-a");
    assertTrue(ca.claimed());
    assertTrue(claim(b, "worker-b").claimed());
    Claim waiting = claim(c, "worker-c");
    assertFalse(waiting.claimed());
    assertTrue(waiting.ack());
    assertEquals("RETRY_WAIT", row(c).status());
    assertEquals(1, row(c).attempt());
    assertTrue(claim(d, "worker-d").claimed());
    assertTrue(claim(e, "worker-e").claimed());
    String f = submit(admin, "global-wait").task().id();
    assertFalse(claim(f, "worker-f").claimed());
    assertEquals(4L, redis.opsForZSet().zCard(PREFIX + "ai:running"));
    assertEquals(2L, redis.opsForZSet().zCard(PREFIX + "ai:running:" + owner.id));
    tasks.finish(a, finish(ca, "worker-a", "SUCCEEDED", false));
    advance(1);
    tasks.progress(
      b,
      new ProgressBody(
        "worker-b",
        row(b).runVersion(),
        row(b).leaseToken(),
        1,
        10,
        "SIMULATING",
        null
      )
    );
    advance(2);
    tasks.maintain();
    assertEquals("QUEUED", row(c).status());
    assertTrue(claim(c, "worker-c").claimed());
    assertEquals(3, ledger());
  }

  @Test
  void renewalAndDuplicateProgressAreMonotonicAndIdempotent() {
    String id = submit();
    Claim c = claim(id, "worker-a");
    advance(2);
    tasks.progress(id, progress(c, 1, 50, "中文 ✓\n"));
    long seq = row(id).eventSeq();
    tasks.progress(id, progress(c, 1, 50, "中文 ✓\n"));
    assertEquals(seq, row(id).eventSeq());
    assertEquals("中文 ✓\n", tasks.detail(owner, id).output());
    advance(2);
    tasks.progress(id, progress(c, 2, 20, null));
    assertEquals("RUNNING", row(id).status());
    assertEquals(50, row(id).progress());
    assertEquals(1, row(id).attempt());
    tasks.finish(id, finish(c, "worker-a", "SUCCEEDED", false));
    assertEquals("SUCCEEDED", row(id).status());
    assertEquals(0L, redis.opsForZSet().zCard(PREFIX + "ai:running"));
  }

  @Test
  void expiredWorkerIsFencedAndResumesCheckpointInNewAttempt() {
    String id = submit();
    Claim old = claim(id, "worker-a");
    tasks.progress(id, progress(old, 1, 50, "checkpoint\n"));
    advance(4);
    tasks.maintain();
    assertEquals("RETRY_WAIT", row(id).status());
    assertEquals(2, row(id).attempt());
    assertTrue(tasks.finish(id, finish(old, "worker-a", "SUCCEEDED", false)).ack());
    assertNull(row(id).result());
    advance(5);
    tasks.maintain();
    Claim replacement = claim(id, "worker-new");
    assertEquals(50, replacement.resumeProgress());
    assertTrue(replacement.runVersion() > old.runVersion());
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        tasks.finish(id, finish(old, "worker-a", "SUCCEEDED", false))
      ).status
    );
    assertFalse(runtime.lease("RELEASE", row(id), old.leaseToken(), now));
    tasks.finish(id, finish(replacement, "worker-new", "SUCCEEDED", false));
    assertEquals(1, ledger());
    assertEquals(2, tasks.detail(owner, id).attempts().size());
  }

  @Test
  void cancellationAndDisabledOwnerDoNotRefundOrResurrect() {
    String id = submit();
    Claim c = claim(id, "worker-a");
    tasks.cancel(owner, id, "cancel");
    tasks.cancel(owner, id, "cancel-again");
    tasks.finish(id, finish(c, "worker-a", "SUCCEEDED", false));
    assertEquals("CANCELLED", row(id).status());
    assertNull(row(id).result());
    assertEquals(1, ledger());
    String queued = submit();
    jdbc.update("UPDATE app_user SET status=0 WHERE id=?", owner.id);
    assertFalse(claim(queued, "other-worker").claimed());
    assertEquals("CANCELLED", row(queued).status());
    assertEquals(2, ledger());
  }

  @Test
  void cancellationOfDeadWorkerEndsAfterLeaseWithoutRetry() {
    String id = submit();
    claim(id, "worker-a");
    tasks.cancel(owner, id, "cancel");
    advance(4);
    tasks.maintain();
    assertEquals("CANCELLED", row(id).status());
    assertEquals(1, row(id).attempt());
    assertEquals(1, ledger());
  }

  @Test
  void automaticAndManualRetryAreBoundedAndDoNotDebitAgain() {
    String id = submit();
    Claim one = claim(id, "worker-a");
    tasks.finish(id, finish(one, "worker-a", "FAILED", true));
    assertEquals(2, row(id).attempt());
    advance(5);
    tasks.maintain();
    Claim two = claim(id, "worker-b");
    tasks.finish(id, finish(two, "worker-b", "FAILED", true));
    advance(10);
    tasks.maintain();
    Claim three = claim(id, "worker-c");
    tasks.finish(id, finish(three, "worker-c", "FAILED", true));
    assertEquals("FAILED", row(id).status());
    assertEquals(3, row(id).attempt());
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        tasks.retry(owner, id, new RetryBody(row(id).runVersion()), "retry")
      ).status
    );
    assertEquals(1, ledger());
    String manual = submit();
    Claim run = claim(manual, "worker-a");
    tasks.finish(manual, finish(run, "worker-a", "FAILED", false));
    long version = row(manual).runVersion();
    tasks.retry(owner, manual, new RetryBody(version), "retry");
    tasks.retry(owner, manual, new RetryBody(version), "same-retry");
    assertEquals(2, row(manual).attempt());
    assertEquals(2, ledger());
    assertEquals(
      404,
      assertThrows(ApiException.class, () ->
        tasks.retry(other, manual, new RetryBody(version), "foreign")
      ).status
    );
  }

  @Test
  void lostRedisAiStateRebuildsFromFactsWithoutRestoringFullQuota() {
    String running = submit();
    claim(running, "worker-a");
    String queued = submit();
    outbox.publish();
    var keys = new ArrayList<String>();
    try (
      var cursor = redis.scan(
        ScanOptions.scanOptions()
          .match(PREFIX + "*")
          .build()
      )
    ) {
      cursor.forEachRemaining(keys::add);
    }
    redis.delete(keys);
    assertEquals(18, tasks.quota(owner).remaining());
    assertEquals(2, ledger());
    assertEquals(1L, redis.opsForZSet().zCard(PREFIX + "ai:running"));
    assertEquals("RUNNING", row(running).status());
    assertTrue(row(queued).dispatchVersion() > 1);
    outbox.publish();
    assertTrue(redis.opsForStream().size(tasks.stream()) >= 1);
    redis.delete(quotaKey());
    assertEquals(18, tasks.quota(owner).remaining());
  }

  String quotaKey() {
    return tasks.quotaKey(owner.id, runtime.day());
  }

  @Test
  void wrongTypesFailClosedAndNextDayKeepsOriginalIntentDebit() {
    runtime.locked(() -> null);
    redis.opsForList().leftPush(quotaKey(), "invalid");
    assertEquals(503, assertThrows(ApiException.class, () -> submit(owner, "wrong-type")).status);
    assertEquals(0, ledger());
    String otherIntent = UUID.randomUUID().toString();
    runtime.transaction(() -> {
      repository.insert(
        otherIntent,
        other.id,
        "unblocked-intent",
        AuthService.hash(repository.encode(input())),
        input(),
        runtime.day(),
        3
      );
      return null;
    });
    tasks.maintain();
    assertTrue(row(otherIntent).admitted()); // 一个用户的坏 Key 不得饿死其他用户的补偿。
    redis.delete(quotaKey());
    tasks.maintain();
    assertEquals(1, ledger());
    String original = repository.intent(owner.id, "wrong-type").id();
    advance(86400);
    assertEquals(20, tasks.quota(owner).remaining());
    assertEquals(original, submit(owner, "wrong-type").task().id());
    assertEquals(0, tasks.quota(owner).used());
  }

  @Test
  void quotaAdjustmentIsAuditedAndDoesNotForgivePastUsage() {
    submit();
    tasks.editQuota(admin, owner.id, new QuotaBody(0, 1), "quota-update");
    assertEquals(0, tasks.quota(owner).remaining());
    assertEquals(1, tasks.quota(owner).used());
    assertEquals(429, assertThrows(ApiException.class, () -> submit()).status);
    tasks.editQuota(admin, owner.id, new QuotaBody(5, 2), "quota-increase");
    assertEquals(4, tasks.quota(owner).remaining());
    assertEquals(
      2,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM audit_log WHERE actor_id=? AND action='AI_QUOTA_UPDATE'",
        Integer.class,
        admin.id
      )
    );
  }

  @Test
  void httpProtocolsPermissionsAndMetadataStayPrivate() {
    String id = submit();
    var ownerHeaders = headers(owner);
    var otherHeaders = headers(other);
    var adminHeaders = headers(admin);
    assertEquals(
      404,
      http
        .exchange("/api/ai/tasks/" + id, HttpMethod.GET, new HttpEntity<>(otherHeaders), Map.class)
        .getStatusCode()
        .value()
    );
    assertEquals(
      404,
      http
        .exchange(
          "/api/ai/tasks/" + id + "/events",
          HttpMethod.GET,
          new HttpEntity<>(adminHeaders),
          String.class
        )
        .getStatusCode()
        .value()
    );
    assertEquals(
      403,
      http
        .exchange(
          "/api/admin/ai/runtime",
          HttpMethod.GET,
          new HttpEntity<>(ownerHeaders),
          Map.class
        )
        .getStatusCode()
        .value()
    );
    String ops = http
      .exchange("/api/admin/tasks", HttpMethod.GET, new HttpEntity<>(adminHeaders), String.class)
      .getBody();
    assertFalse(ops.contains("private-prompt"));
    assertFalse(ops.contains("\"title\""));
    assertFalse(ops.contains("\"result\""));
    assertFalse(ops.contains("\"output\""));
    assertEquals(
      401,
      post("/internal/ai/tasks/" + id + "/start", new ClaimBody("forged", 1, 1L), ownerHeaders)
        .getStatusCode()
        .value()
    );
    assertEquals(
      400,
      post("/internal/ai/tasks/" + id + "/start", Map.of("workerId", "legacy"), worker())
        .getStatusCode()
        .value()
    );
    ownerHeaders.remove("X-CSRF-Token");
    assertEquals(
      403,
      post("/api/ai/tasks/" + id + "/retry", new RetryBody(0), ownerHeaders)
        .getStatusCode()
        .value()
    );
    assertEquals(
      200,
      http
        .exchange("/internal/ai/protocol", HttpMethod.GET, new HttpEntity<>(worker()), Map.class)
        .getStatusCode()
        .value()
    );
  }

  @Test
  void sseReplaysCommittedEventsAndResetsAfterHistoryGap() throws Exception {
    String id = submit();
    Claim c = claim(id, "worker-a");
    tasks.finish(id, finish(c, "worker-a", "SUCCEEDED", false));
    var h = headers(owner);
    String cookie = h.getFirst("Cookie");
    var client = HttpClient.newHttpClient();
    var request = HttpRequest.newBuilder(
      URI.create("http://127.0.0.1:" + port + "/api/ai/tasks/" + id + "/events")
    )
      .header("Cookie", cookie)
      .header("Last-Event-ID", "1-0")
      .timeout(Duration.ofSeconds(15))
      .build();
    var response = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode());
    assertTrue(response.body().contains("event:status"));
    assertFalse(response.body().contains("id:1-0"));
    assertEquals(1, ledger());
    runtime.locked(() -> {
      for (int i = 0; i < 270; i++) repository.event(id, "progress", Map.of());
      return null;
    });
    var reset = client.send(request, HttpResponse.BodyHandlers.ofString());
    assertTrue(reset.body().contains("event:reset"));
    assertTrue(reset.body().contains("持久化的中文结果"));
    assertEquals(1, ledger());
  }

  @Test
  void existingSseClosesOnLogoutAndUserDisable() throws Exception {
    for (boolean disable : new boolean[] { false, true }) {
      String id = submit();
      var h = headers(owner);
      var request = HttpRequest.newBuilder(
        URI.create("http://127.0.0.1:" + port + "/api/ai/tasks/" + id + "/events")
      )
        .header("Cookie", h.getFirst("Cookie"))
        .timeout(Duration.ofSeconds(10))
        .build();
      var response = HttpClient.newHttpClient().send(
        request,
        HttpResponse.BodyHandlers.ofInputStream()
      );
      assertEquals(200, response.statusCode());
      var reader = Executors.newSingleThreadExecutor();
      try (var body = response.body()) {
        var ended = reader.submit(() ->
          new String(body.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
        );
        if (disable) jdbc.update(
          "UPDATE app_user SET status=0,auth_version=auth_version+1 WHERE id=?",
          owner.id
        );
        else assertEquals(200, post("/api/auth/logout", null, h).getStatusCode().value());
        assertTrue(ended.get(5, TimeUnit.SECONDS).contains("event:snapshot"));
      } finally {
        reader.shutdownNow();
      }
    }
  }
}
