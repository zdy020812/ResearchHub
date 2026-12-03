package com.researchhub.aitask;

import static com.researchhub.aitask.Tasks.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.user.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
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
      "app.ai-worker-token=m3-test-worker-service-token-at-least-32-characters"
    })
class TaskIntegrationTest {
  static final String PREFIX = "researchhub:test:m3a:" + UUID.randomUUID() + ":";
  static final String TOKEN = "m3-test-worker-service-token-at-least-32-characters";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry registry) {
    registry.add("app.redis-prefix", () -> PREFIX);
  }

  @Autowired TaskService tasks;
  @MockitoSpyBean TaskRepository repository;
  @Autowired JdbcTemplate jdbc;
  @Autowired StringRedisTemplate redis;
  @Autowired UserMapper users;
  @Autowired Passwords passwords;
  @Autowired AuthService auth;
  @Autowired TestRestTemplate http;
  @MockitoBean JavaMailSender mail;

  @MockitoBean(name = "aiTaskClock")
  Clock clock;

  final List<Long> ids = new ArrayList<>();
  User owner, other, admin;

  @BeforeEach
  void setup() {
    when(clock.instant()).thenReturn(Instant.parse("2026-12-03T08:00:00Z"));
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

  @AfterEach
  void cleanup() {
    for (long id : ids) {
      jdbc.update(
          "DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id=?)", id);
      jdbc.update("DELETE FROM quota_ledger WHERE user_id=?", id);
      jdbc.update("DELETE FROM ai_task WHERE user_id=?", id);
      jdbc.update("DELETE FROM ai_quota_day WHERE user_id=?", id);
      jdbc.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", id, id);
      users.deleteById(id);
    }
    Set<String> keys = redis.keys(PREFIX + "*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
  }

  Input input() {
    return new Input("仅本人可见的研究任务", "private-prompt-" + owner.id, "SUCCESS", 1);
  }

  Submitted submit(User user, String key) {
    return tasks.submit(user, key, input(), "m3-test");
  }

  long count(String table) {
    return jdbc.queryForObject(
        "SELECT COUNT(*) FROM " + table + " WHERE user_id=?", Long.class, owner.id);
  }

  HttpHeaders headers(User user) {
    var response = new MockHttpServletResponse();
    auth.loginPassword(
        user.email, "m3-test-secret", "m3-test-" + UUID.randomUUID(), false, response);
    HttpHeaders h = new HttpHeaders();
    List<String> cookies = new ArrayList<>();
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
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    h.set("X-Worker-Token", TOKEN);
    return h;
  }

  ResponseEntity<Map> post(String path, Object body, HttpHeaders headers) {
    return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers), Map.class);
  }

  @Test
  void hundredDistinctRequestsAdmitExactlyTwenty() throws Exception {
    var pool = Executors.newFixedThreadPool(100);
    var start = new CountDownLatch(1);
    List<Future<Integer>> results = new ArrayList<>();
    try {
      for (int i = 0; i < 100; i++) {
        final int index = i;
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  try {
                    submit(owner, "distinct-" + index);
                    return 202;
                  } catch (ApiException e) {
                    return e.status;
                  }
                }));
      }
      start.countDown();
      int accepted = 0, rejected = 0;
      for (var result : results) {
        int status = result.get(40, TimeUnit.SECONDS);
        if (status == 202) accepted++;
        else if (status == 429) rejected++;
        else fail("unexpected status " + status);
      }
      assertEquals(20, accepted);
      assertEquals(80, rejected);
      assertEquals(20, count("ai_task"));
      assertEquals(20, count("quota_ledger"));
      assertEquals(
          "0", redis.opsForValue().get(tasks.quotaKey(owner.id, LocalDate.parse("2026-12-03"))));
      assertEquals(20, redis.opsForStream().size(tasks.stream()));
      assertEquals(0, tasks.quota(owner).remaining());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void hundredRepeatedRequestsReturnOneIdAndOneDebit() throws Exception {
    var pool = Executors.newFixedThreadPool(100);
    var start = new CountDownLatch(1);
    List<Future<Submitted>> results = new ArrayList<>();
    try {
      for (int i = 0; i < 100; i++)
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return submit(owner, "same-intent-key");
                }));
      start.countDown();
      Set<String> taskIds = new HashSet<>();
      int fresh = 0;
      for (var future : results) {
        var result = future.get(40, TimeUnit.SECONDS);
        taskIds.add(result.task().id());
        if (!result.replayed()) fresh++;
      }
      assertEquals(1, taskIds.size());
      assertEquals(1, fresh);
      assertEquals(1, count("ai_task"));
      assertEquals(1, count("quota_ledger"));
      assertEquals(1, redis.opsForStream().size(tasks.stream()));
      assertEquals(19, tasks.quota(owner).remaining());
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void persistentIdempotencySurvivesRedisExpiryAndRejectsChangedPayload() {
    var first = submit(owner, "stable-intent");
    redis.delete(tasks.idemKey(owner.id, "stable-intent"));
    var again = submit(owner, "stable-intent");
    assertTrue(again.replayed());
    assertEquals(first.task().id(), again.task().id());
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () ->
                    tasks.submit(
                        owner,
                        "stable-intent",
                        new Input("different", "different", "SUCCESS", 1),
                        "test"))
            .status);
    assertNotEquals(first.task().id(), submit(other, "stable-intent").task().id());
    assertEquals(1, count("quota_ledger"));
  }

  @Test
  void queueContainsOnlyIdentifiersAndQuotaHasBoundedTtl() {
    var task = submit(owner, "stream-safety");
    var messages =
        redis
            .opsForStream()
            .range(tasks.stream(), org.springframework.data.domain.Range.unbounded());
    assertEquals(1, messages.size());
    assertEquals(Set.of("taskId", "attempt"), messages.get(0).getValue().keySet());
    assertEquals(task.task().id(), messages.get(0).getValue().get("taskId"));
    assertTrue(redis.getExpire(tasks.idemKey(owner.id, "stream-safety")) > 86300);
    assertTrue(redis.getExpire(tasks.quotaKey(owner.id, LocalDate.parse("2026-12-03"))) > 0);
  }

  @Test
  void wrongRedisTypesFailBeforeAnyQuotaDeduction() {
    redis.opsForValue().set(tasks.stream(), "wrong-type");
    assertEquals(503, assertThrows(ApiException.class, () -> submit(owner, "wrong-stream")).status);
    assertEquals(0, count("ai_task"));
    assertEquals(0, count("quota_ledger"));
    assertFalse(redis.hasKey(tasks.quotaKey(owner.id, LocalDate.parse("2026-12-03"))));
  }

  @Test
  void lostQuotaFailsClosedButExistingIntentCanStillBeRead() {
    var first = submit(owner, "before-loss");
    redis.delete(tasks.quotaKey(owner.id, LocalDate.parse("2026-12-03")));
    assertEquals(
        503, assertThrows(ApiException.class, () -> submit(owner, "after-loss-key")).status);
    assertFalse(tasks.quota(owner).available());
    assertEquals(0, tasks.quota(owner).remaining());
    assertEquals(first.task().id(), submit(owner, "before-loss").task().id());
    assertEquals(1, count("ai_task"));
  }

  @Test
  void sqlFailureRollsBackRowsAndBestEffortRedisAdmission() {
    doThrow(new org.springframework.dao.DataIntegrityViolationException("test rollback"))
        .when(repository)
        .debit(anyString(), eq(owner.id), any(LocalDate.class));
    assertThrows(
        org.springframework.dao.DataAccessException.class, () -> submit(owner, "db-failure-key"));
    assertEquals(0, count("ai_task"));
    assertEquals(0, count("quota_ledger"));
    assertEquals(0, redis.opsForStream().size(tasks.stream()));
    assertFalse(redis.hasKey(tasks.idemKey(owner.id, "db-failure-key")));
    assertEquals(
        "20", redis.opsForValue().get(tasks.quotaKey(owner.id, LocalDate.parse("2026-12-03"))));
  }

  @Test
  void dailyBoundaryUsesShanghaiAndOldIntentDoesNotChargeNewDay() {
    when(clock.instant()).thenReturn(Instant.parse("2026-12-03T15:59:50Z"));
    var first = submit(owner, "midnight-key");
    assertEquals("2026-12-03", tasks.quota(owner).day());
    when(clock.instant()).thenReturn(Instant.parse("2026-12-03T16:00:01Z"));
    assertEquals("2026-12-04", tasks.quota(owner).day());
    assertEquals(20, tasks.quota(owner).remaining());
    assertEquals(first.task().id(), submit(owner, "midnight-key").task().id());
    assertEquals(20, tasks.quota(owner).remaining());
    submit(owner, "next-day-key");
    assertEquals(19, tasks.quota(owner).remaining());
  }

  @Test
  void stateMachineRejectsWrongWorkerAndKeepsTerminalResult() {
    String id = submit(owner, "state-machine").task().id();
    var claim = tasks.claim(id, new ClaimBody("worker-a"));
    assertTrue(claim.claimed());
    assertTrue(tasks.claim(id, new ClaimBody("worker-a")).claimed());
    assertFalse(tasks.claim(id, new ClaimBody("worker-b")).claimed());
    assertEquals(
        409,
        assertThrows(
                ApiException.class,
                () ->
                    tasks.progress(
                        id, new ProgressBody("worker-b", claim.runVersion(), 20, "SIMULATING")))
            .status);
    tasks.progress(id, new ProgressBody("worker-a", claim.runVersion(), 60, "SIMULATING"));
    tasks.progress(id, new ProgressBody("worker-a", claim.runVersion(), 10, "SIMULATING"));
    assertEquals(60, tasks.detail(owner, id).task().progress());
    tasks.finish(id, new FinishBody("worker-a", claim.runVersion(), "SUCCEEDED", "# saved result"));
    tasks.finish(id, new FinishBody("worker-a", claim.runVersion(), "FAILED", null));
    assertEquals("# saved result", tasks.detail(owner, id).result());
    assertEquals("SUCCEEDED", tasks.cancel(owner, id, "test").status());
    assertFalse(tasks.claim(id, new ClaimBody("worker-c")).claimed());
    assertEquals(1, count("quota_ledger"));
  }

  @Test
  void queuedAndRunningCancellationAreIdempotentAndNotRefunded() {
    String queued = submit(owner, "cancel-queued").task().id();
    assertEquals("CANCELLED", tasks.cancel(owner, queued, "test").status());
    assertEquals("CANCELLED", tasks.cancel(owner, queued, "test").status());
    assertFalse(tasks.claim(queued, new ClaimBody("worker")).claimed());
    String running = submit(owner, "cancel-running").task().id();
    var claim = tasks.claim(running, new ClaimBody("worker"));
    assertEquals("CANCEL_REQUESTED", tasks.cancel(owner, running, "test").status());
    assertTrue(
        tasks
            .progress(running, new ProgressBody("worker", claim.runVersion(), 40, "SIMULATING"))
            .shouldCancel());
    tasks.finish(running, new FinishBody("worker", claim.runVersion(), "SUCCEEDED", "late result"));
    assertEquals("CANCELLED", tasks.detail(owner, running).task().status());
    assertNull(tasks.detail(owner, running).result());
    assertEquals(18, tasks.quota(owner).remaining());
  }

  @Test
  void failureAndDisabledOwnerDoNotProducePrivateResults() {
    String id = submit(owner, "failure-result").task().id();
    var claim = tasks.claim(id, new ClaimBody("worker"));
    tasks.finish(id, new FinishBody("worker", claim.runVersion(), "FAILED", null));
    assertEquals("MOCK_FAILURE", tasks.detail(owner, id).task().errorCode());
    String disabled = submit(owner, "disabled-owner").task().id();
    jdbc.update("UPDATE app_user SET status=0 WHERE id=?", owner.id);
    assertFalse(tasks.claim(disabled, new ClaimBody("worker")).claimed());
    assertEquals("CANCELLED", repository.find(disabled, false).status());
  }

  @Test
  void httpAuthenticationPrivacyAndInputValidation() {
    HttpHeaders h = headers(owner);
    h.set("Idempotency-Key", "http-intent-key");
    var accepted = post("/api/ai/tasks", input(), h);
    assertEquals(202, accepted.getStatusCode().value());
    String id = (String) ((Map) accepted.getBody().get("task")).get("id");
    assertEquals(200, post("/api/ai/tasks", input(), h).getStatusCode().value());
    assertEquals(
        404,
        http.exchange(
                "/api/ai/tasks/" + id, HttpMethod.GET, new HttpEntity<>(headers(other)), Map.class)
            .getStatusCode()
            .value());
    assertEquals(
        404,
        http.exchange(
                "/api/ai/tasks/" + id, HttpMethod.GET, new HttpEntity<>(headers(admin)), Map.class)
            .getStatusCode()
            .value());
    assertEquals(
        403,
        http.exchange(
                "/api/admin/tasks", HttpMethod.GET, new HttpEntity<>(headers(owner)), Map.class)
            .getStatusCode()
            .value());
    var metadata =
        http.exchange(
            "/api/admin/tasks", HttpMethod.GET, new HttpEntity<>(headers(admin)), Map.class);
    assertEquals(200, metadata.getStatusCode().value());
    String body = metadata.getBody().toString();
    assertFalse(body.contains(input().prompt()));
    assertFalse(body.contains(input().title()));
    assertFalse(body.contains("result="));
    assertEquals(
        401,
        post("/internal/ai/tasks/" + id + "/start", new ClaimBody("worker"), h)
            .getStatusCode()
            .value());
    assertEquals(
        200,
        post("/internal/ai/tasks/" + id + "/start", new ClaimBody("worker"), worker())
            .getStatusCode()
            .value());
    HttpHeaders missing = headers(owner);
    assertEquals(400, post("/api/ai/tasks", input(), missing).getStatusCode().value());
    missing.set("Idempotency-Key", "invalid-body-key");
    assertEquals(
        400,
        post(
                "/api/ai/tasks",
                Map.of("title", "x", "prompt", "p", "scenario", "REAL_MODEL"),
                missing)
            .getStatusCode()
            .value());
    assertEquals(
        400,
        post("/api/ai/tasks", Map.of("title", "x", "prompt", "p", "userId", other.id), missing)
            .getStatusCode()
            .value());
    missing.set("X-CSRF-Token", "forged");
    assertEquals(403, post("/api/ai/tasks", input(), missing).getStatusCode().value());
    assertEquals(
        200,
        post("/api/admin/tasks/" + id + "/cancel", null, headers(admin)).getStatusCode().value());
    assertEquals("CANCEL_REQUESTED", repository.find(id, false).status());
  }
}
