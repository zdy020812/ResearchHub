package com.researchhub.gpu;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.user.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.*;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(
  webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = {
    "management.health.mail.enabled=false",
    "app.gpu-mock-token=fixture-mock-token-00000000000000000000000",
    "app.gpu-agent-token=fixture-real-token-00000000000000000000000",
  }
)
class GpuIntegrationTest {

  static final String NS = "researchhub:test:m5:" + UUID.randomUUID() + ":";
  static final String MOCK = "fixture-mock-token-00000000000000000000000",
    REAL = "fixture-real-token-00000000000000000000000";

  @DynamicPropertySource
  static void config(DynamicPropertyRegistry r) {
    r.add("app.redis-prefix", () -> NS);
  }

  @Autowired
  GpuBookings bookings;

  @Autowired
  GpuResources resources;

  @Autowired
  GpuTelemetry telemetry;

  @Autowired
  JdbcTemplate db;

  @Autowired
  StringRedisTemplate redis;

  @Autowired
  UserMapper users;

  @Autowired
  AuthService auth;

  @Autowired
  Passwords passwords;

  @Autowired
  TestRestTemplate http;

  @Autowired
  ObjectMapper json;

  @Autowired
  TransactionTemplate tx;

  @MockitoBean
  GpuClock clock;

  AtomicReference<Instant> now;
  List<User> actors;
  User admin, owner, other;
  String a, b;
  Instant start;

  @BeforeEach
  void before() {
    now = new AtomicReference<>(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS));
    when(clock.now()).thenAnswer(c -> now.get());
    actors = new ArrayList<>();
    admin = user(1);
    owner = user(0);
    other = user(0);
    resources.seedDemo();
    a = device(0);
    b = device(1);
    start = Instant.ofEpochSecond((now.get().getEpochSecond() / 1800 + 1) * 1800);
  }

  User user(int role) {
    User u = new User();
    u.email = "gpu-it-" + UUID.randomUUID() + "@example.org";
    u.nickname = "GPU测试";
    u.role = role;
    u.status = 1;
    u.authVersion = 0L;
    users.insert(u);
    actors.add(u);
    return u;
  }

  String device(int i) {
    return db.queryForObject(
      "SELECT id FROM gpu_device WHERE namespace=? AND gpu_index=?",
      String.class,
      NS,
      i
    );
  }

  String slot(String d) {
    return db.queryForObject(
      "SELECT id FROM gpu_slot WHERE namespace=? AND device_id=? ORDER BY start_at LIMIT 1",
      String.class,
      NS,
      d
    );
  }

  String submit(User u, String s) {
    return (String) bookings.submit(u, s, UUID.randomUUID().toString(), NS).get("id");
  }

  String state(String id) {
    return (String) bookings.detail(owner, id).get("status");
  }

  HttpHeaders headers(User u) {
    u.passwordHash = passwords.encode("gpu-fixture-password");
    users.updateById(u);
    var response = new MockHttpServletResponse();
    auth.loginPassword(
      u.email,
      "gpu-fixture-password",
      "gpu-ip-" + UUID.randomUUID(),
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

  GpuTelemetry.Sample sample(int mem, int util) {
    var gs = new ArrayList<GpuTelemetry.Gpu>();
    for (int i = 0; i < 5; i++) gs.add(
      new GpuTelemetry.Gpu(
        String.format("GPU-DEMO-5090-%08d", i),
        i,
        "NVIDIA GeForce RTX 5090",
        32604,
        mem,
        util,
        55,
        120.,
        30
      )
    );
    return new GpuTelemetry.Sample("demo-5090", now.get(), gs, 1L);
  }

  MockHttpServletRequest signed(byte[] body, String token) throws Exception {
    var r = new MockHttpServletRequest();
    String sent = String.valueOf(now.get().getEpochSecond()),
      nonce = UUID.randomUUID().toString();
    Mac m = Mac.getInstance("HmacSHA256");
    m.init(new SecretKeySpec(token.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
    m.update((sent + "\n" + nonce + "\n").getBytes(StandardCharsets.UTF_8));
    r.addHeader("X-GPU-Sent-At", sent);
    r.addHeader("X-GPU-Nonce", nonce);
    r.addHeader("X-GPU-Signature", HexFormat.of().formatHex(m.doFinal(body)));
    return r;
  }

  @AfterEach
  void cleanup() {
    for (String table : List.of(
      "gpu_reservation_slot",
      "gpu_sample",
      "gpu_telemetry",
      "gpu_outbox",
      "gpu_user_claim",
      "gpu_reservation",
      "gpu_slot",
      "gpu_device",
      "gpu_server",
      "gpu_runtime"
    ))
      db.update("DELETE FROM " + table + " WHERE namespace=?", NS);
    db.update("DELETE FROM audit_log WHERE request_id=?", NS);
    for (User u : actors) {
      db.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", u.id, u.id);
      users.deleteById(u.id);
    }
    try (
      var c = redis.scan(
        ScanOptions.scanOptions()
          .match(NS + "*")
          .count(200)
          .build()
      )
    ) {
      var keys = new ArrayList<String>();
      c.forEachRemaining(keys::add);
      if (!keys.isEmpty()) redis.delete(keys);
    }
  }

  @Test
  void asynchronousConfirmationIdempotencyAndPrivacy() {
    String key = UUID.randomUUID().toString();
    var r = bookings.submit(owner, slot(a), key, NS);
    String id = (String) r.get("id");
    assertEquals("PENDING", r.get("status"));
    assertEquals(id, bookings.submit(owner, slot(a), key, NS).get("id"));
    bookings.tick();
    assertEquals("CONFIRMED", state(id));
    assertThrows(ApiException.class, () -> bookings.submit(owner, slot(b), key, NS));
    assertEquals(403, assertThrows(ApiException.class, () -> bookings.detail(other, id)).status);
    assertFalse(bookings.list(other, false).toString().contains(id));
  }

  @Test
  void userCannotTakeTwoCardsAtTheSameTime() {
    String id = submit(owner, slot(a)),
      second = submit(owner, slot(b));
    bookings.tick();
    assertEquals(
      1,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_reservation WHERE namespace=? AND status='CONFIRMED'",
        Integer.class,
        NS
      )
    );
    assertTrue(List.of("CONFIRMED", "REJECTED").contains(state(id)));
    assertNotEquals(state(id), state(second));
  }

  @Test
  void cancellationIsIdempotentAndCannotReleaseAnotherOwner() {
    String id = submit(owner, slot(a));
    bookings.tick();
    bookings.cancel(owner, id, false, "", NS);
    bookings.cancel(owner, id, false, "", NS);
    String next = submit(other, slot(a));
    bookings.tick();
    bookings.cancel(owner, id, false, "", NS);
    assertEquals(
      next,
      db.queryForObject("SELECT booking_id FROM gpu_slot WHERE id=?", String.class, slot(a))
    );
    assertEquals("CONFIRMED", bookings.detail(other, next).get("status"));
  }

  @Test
  void pendingCancellationAndConfirmationRace() throws Exception {
    String id = submit(owner, slot(a));
    var pool = Executors.newFixedThreadPool(2);
    try {
      var cancel = pool.submit(() -> bookings.cancel(owner, id, false, "", NS));
      var confirm = pool.submit(() -> bookings.tick());
      cancel.get(10, TimeUnit.SECONDS);
      confirm.get(10, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertEquals("CANCELLED", state(id));
    assertEquals(
      0,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
    assertEquals(
      "OPEN",
      db.queryForObject("SELECT status FROM gpu_slot WHERE id=?", String.class, slot(a))
    );
  }

  @Test
  void closedSlotCannotBeConfirmedAfterRequest() {
    String id = submit(owner, slot(a));
    resources.toggleSlot(admin, slot(a), false, NS);
    bookings.tick();
    assertEquals("REJECTED", state(id));
    assertEquals(
      "CLOSED",
      db.queryForObject("SELECT status FROM gpu_slot WHERE id=?", String.class, slot(a))
    );
  }

  @Test
  void expiryAndAdministrativeCancellationNeverReopenPastSlots() {
    String id = submit(owner, slot(a));
    bookings.tick();
    now.set(start.plusSeconds(10));
    assertThrows(ApiException.class, () -> bookings.cancel(owner, id, false, "", NS));
    assertThrows(ApiException.class, () -> bookings.cancel(admin, id, true, "", NS));
    bookings.cancel(admin, id, true, "管理员处理", NS);
    assertEquals(
      "CLOSED",
      db.queryForObject("SELECT status FROM gpu_slot WHERE id=?", String.class, slot(a))
    );
  }

  @Test
  void usageAndCompletionAreIndependentOfObservation() {
    String id = submit(owner, slot(a));
    bookings.tick();
    assertThrows(ApiException.class, () -> bookings.usage(owner, id, "IN_USE", NS));
    now.set(start.plusSeconds(1));
    bookings.usage(owner, id, "IN_USE", NS);
    bookings.usage(owner, id, "CONFLICT", NS);
    assertEquals("CONFIRMED", state(id));
    assertEquals("CONFLICT", bookings.detail(owner, id).get("usage_status"));
    now.set(start.plusSeconds(1801));
    bookings.tick();
    assertEquals("COMPLETED", state(id));
    assertEquals(
      0,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
  }

  @Test
  void redisLossRebuildsConfirmedClaimsAndPendingIntents() {
    String id = submit(owner, slot(a));
    bookings.tick();
    String pending = submit(other, slot(b));
    try (
      var c = redis.scan(
        ScanOptions.scanOptions()
          .match(NS + "gpu:booking:*")
          .count(100)
          .build()
      )
    ) {
      var keys = new ArrayList<String>();
      c.forEachRemaining(keys::add);
      redis.delete(keys);
    }
    bookings.tick();
    bookings.tick();
    assertEquals("CONFIRMED", state(id));
    assertEquals("CONFIRMED", bookings.detail(other, pending).get("status"));
    assertEquals(id, redis.opsForValue().get(bookings.slotKey(slot(a))));
  }

  @Test
  void duplicateConsumerMessageDoesNotDuplicateClaims() {
    String id = submit(owner, slot(a));
    bookings.tick();
    redis.opsForStream().add(bookings.stream(), Map.of("reservationId", id));
    bookings.tick();
    assertEquals(
      1,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
    assertEquals(
      0,
      redis.opsForStream().pending(bookings.stream(), bookings.group()).getTotalPendingMessages()
    );
  }

  @Test
  void disabledAccountOrDeviceCannotAcquireNewClaims() {
    String id = submit(owner, slot(a));
    db.update("UPDATE app_user SET status=0 WHERE id=?", owner.id);
    bookings.tick();
    assertEquals("REJECTED", state(id));
    resources.deviceEnabled(admin, a, false, NS);
    assertThrows(ApiException.class, () -> submit(other, slot(a)));
  }

  @Test
  void publicationPreservesClosuresAndRejectsBadPeriods() {
    assertThrows(ApiException.class, () ->
      resources.publish(owner, a, start, start.plusSeconds(1800), NS)
    );
    assertThrows(ApiException.class, () ->
      resources.publish(admin, a, start.plusSeconds(1), start.plusSeconds(1800), NS)
    );
    resources.toggleSlot(admin, slot(a), false, NS);
    assertEquals(0, resources.publish(admin, a, start, start.plusSeconds(1800), NS));
    assertEquals(
      "CLOSED",
      db.queryForObject("SELECT status FROM gpu_slot WHERE id=?", String.class, slot(a))
    );
  }

  @Test
  void authenticatedSamplesRejectReplayCrossSourceAndOldData() throws Exception {
    byte[] body = json.writeValueAsBytes(sample(24000, 8));
    var r = signed(body, MOCK);
    telemetry.accept(r, body, true);
    assertEquals(
      409,
      assertThrows(ApiException.class, () -> telemetry.accept(r, body, true)).status
    );
    assertEquals(
      401,
      assertThrows(ApiException.class, () ->
        telemetry.accept(signed(body, REAL), body, true)
      ).status
    );
    assertEquals(
      403,
      assertThrows(ApiException.class, () ->
        telemetry.accept(signed(body, REAL), body, false)
      ).status
    );
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        telemetry.accept(signed(body, MOCK), body, true)
      ).status
    );
    assertEquals("BUSY", telemetry.latest().get(0).get("observation"));
    assertEquals(5, telemetry.latest().size());
  }

  @Test
  void idleRequiresThreeSamplesAndLossBecomesUnknown() {
    for (int n = 0; n < 3; n++) {
      telemetry.store(sample(80, 0), true);
      if (n < 2) assertNotEquals("LIKELY_IDLE", telemetry.latest().get(0).get("observation"));
      now.set(now.get().plusSeconds(15));
    }
    assertEquals("LIKELY_IDLE", telemetry.latest().get(0).get("observation"));
    now.set(now.get().plusSeconds(91));
    assertEquals("UNKNOWN", telemetry.latest().get(0).get("observation"));
    assertFalse((Boolean) telemetry.latest().get(0).get("fresh"));
    assertEquals(3, telemetry.history(a, 120).size());
  }

  @Test
  void scenarioGenerationRejectsLateMockReportsAndNeverChangesReservations() {
    String id = submit(owner, slot(a));
    bookings.tick();
    resources.scenario(admin, "CONFLICT", NS);
    assertThrows(ApiException.class, () -> telemetry.store(sample(80, 0), true));
    assertEquals("CONFIRMED", state(id));
    assertTrue(
      resources
        .servers()
        .stream()
        .allMatch(s -> s.get("source").equals("MOCK"))
    );
  }

  @Test
  void userAndCsrfChecksAreEnforcedByHttp() {
    var h = headers(owner);
    assertEquals(
      403,
      http
        .exchange(
          "/api/admin/gpu-scenario",
          HttpMethod.POST,
          new HttpEntity<>(Map.of("scenario", "RELEASE"), h),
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
          "/api/reservations",
          HttpMethod.POST,
          new HttpEntity<>(Map.of("slotId", slot(a)), h),
          String.class
        )
        .getStatusCode()
        .value()
    );
    assertEquals(
      401,
      http.getForEntity("/api/resources/gpus", String.class).getStatusCode().value()
    );
  }

  @Test
  void publishedMessageSurvivesSqlRollbackAndRetriesOnce() {
    String id = submit(owner, slot(a));
    var r = bookings.reservation(id);
    assertThrows(IllegalStateException.class, () ->
      bookings.locked(() -> {
        redis.execute(
          bookings.dispatch,
          List.of(
            bookings.slotKey(slot(a)),
            bookings.claimKey(owner.id, bookings.instant(r.get("start_at"))),
            bookings.stream(),
            NS + "gpu:booking:dispatch:" + id
          ),
          id
        );
        db.update("UPDATE gpu_outbox SET status='SENT' WHERE reservation_id=?", id);
        throw new IllegalStateException("fixture rollback after redis publish");
      })
    );
    assertEquals(
      "PENDING",
      db.queryForObject("SELECT status FROM gpu_outbox WHERE reservation_id=?", String.class, id)
    );
    bookings.tick();
    assertEquals("CONFIRMED", state(id));
    assertEquals(
      1,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
  }

  @Test
  void committedConfirmationIsRecoveredBeforeAcknowledgement() {
    String id = submit(owner, slot(a));
    bookings.locked(() -> {
      redis.opsForStream().add(bookings.stream(), Map.of("reservationId", id));
      var rows = redis.execute(
        bookings.receive,
        List.of(bookings.stream()),
        bookings.group(),
        "fixture-consumer"
      );
      assertFalse(rows.isEmpty());
      bookings.confirm(id);
      return null;
    });
    assertEquals("CONFIRMED", state(id));
    assertEquals(
      1,
      redis.opsForStream().pending(bookings.stream(), bookings.group()).getTotalPendingMessages()
    );
    bookings.tick();
    assertEquals(
      0,
      redis.opsForStream().pending(bookings.stream(), bookings.group()).getTotalPendingMessages()
    );
    assertEquals(
      1,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
  }

  @Test
  void partialLossOnlyExpiresMissingCard() {
    telemetry.store(sample(80, 0), true);
    now.set(now.get().plusSeconds(100));
    var batch = sample(80, 0);
    telemetry.store(
      new GpuTelemetry.Sample(
        batch.serverId(),
        batch.collectedAt(),
        batch
          .gpus()
          .stream()
          .filter(g -> g.index() != 3)
          .toList(),
        1L
      ),
      true
    );
    var rows = telemetry.latest();
    assertEquals(
      1,
      rows
        .stream()
        .filter(g -> !Boolean.TRUE.equals(g.get("fresh")))
        .count()
    );
    assertEquals(
      3,
      rows
        .stream()
        .filter(g -> !Boolean.TRUE.equals(g.get("fresh")))
        .findFirst()
        .get()
        .get("gpu_index")
    );
  }

  @Test
  void registeredRealDeviceUsesRealCredentialAndNeverOverwritesDemo() {
    resources.createServer(admin, "lab-gpu-01", "真实测试服务器", NS);
    String d = resources.createDevice(
      admin,
      "lab-gpu-01",
      "GPU-REAL-5090-00000001",
      0,
      "NVIDIA GeForce RTX 5090",
      32604,
      NS
    );
    var g = new GpuTelemetry.Gpu(
      "GPU-REAL-5090-00000001",
      0,
      "NVIDIA GeForce RTX 5090",
      32604,
      12000,
      4,
      50,
      null,
      null
    );
    telemetry.store(new GpuTelemetry.Sample("lab-gpu-01", now.get(), List.of(g), null), false);
    assertEquals(6, telemetry.latest().size());
    assertEquals(1, telemetry.history(d, 120).size());
    assertEquals(0, telemetry.history(a, 120).size());
    assertThrows(ApiException.class, () ->
      resources.createDevice(admin, "demo-5090", "GPU-REAL-5090-00000001", 0, "model", 32604, NS)
    );
  }

  @Test
  void realOnlyCollectorRegistersSignedDevicesAndKeepsDemoHistory() throws Exception {
    GpuTelemetry live = new GpuTelemetry(
      db,
      redis,
      tx,
      json,
      clock,
      NS,
      REAL,
      MOCK,
      "lab-gpu-01",
      "实验室服务器",
      true,
      true
    );
    GpuResources liveResources = new GpuResources(bookings, db, clock, NS, true, true);
    GpuBookings liveBookings = new GpuBookings(db, redis, tx, clock, NS, true);
    var card = new GpuTelemetry.Gpu(
      "GPU-REAL-5090-00000003",
      0,
      "NVIDIA GeForce RTX 5090",
      32604,
      12000,
      40,
      50,
      160.5,
      32
    );
    var sample = new GpuTelemetry.Sample("lab-gpu-01", now.get(), List.of(card), null);
    byte[] body = json.writeValueAsBytes(sample);
    assertThrows(ApiException.class, () -> live.accept(signed(body, MOCK), body, false));
    assertTrue(live.latest().isEmpty());
    assertTrue(liveResources.servers().isEmpty());
    assertThrows(ApiException.class, () ->
      liveBookings.openRange(a, start, start.plusSeconds(1800))
    );
    assertThrows(ApiException.class, () -> live.accept(signed(body, MOCK), body, true));
    live.accept(signed(body, REAL), body, false);
    var row = live.latest().get(0);
    String id = (String) row.get("id");
    assertEquals("REAL", row.get("source"));
    assertEquals(160.5, ((Number) row.get("power_w")).doubleValue());
    assertEquals(32, ((Number) row.get("fan_percent")).intValue());
    assertEquals(1, liveResources.servers().size());
    assertEquals(
      "UNPUBLISHED",
      ((Map<?, ?>) ((List<?>) liveResources.availability(owner, id).get("windows")).get(0)).get(
        "status"
      )
    );
    now.set(now.get().plusSeconds(30));
    byte[] next = json.writeValueAsBytes(
      new GpuTelemetry.Sample("lab-gpu-01", now.get(), List.of(card), null)
    );
    live.accept(signed(next, REAL), next, false);
    assertEquals(id, live.latest().get(0).get("id"));
    assertEquals(2, live.history(id, 120).size());
    assertEquals(6, telemetry.latest().size());
    assertThrows(ApiException.class, () ->
      live.store(new GpuTelemetry.Sample("other-server", now.get(), List.of(card), null), false)
    );
    now.set(now.get().plusSeconds(91));
    assertEquals("UNKNOWN", live.latest().get(0).get("observation"));
  }

  @Test
  void recoveryInsideRolledBackRequestStillRepublishesLostPendingMessage() {
    String id = submit(owner, slot(a));
    db.update("UPDATE gpu_outbox SET status='SENT' WHERE reservation_id=?", id);
    redis.delete(bookings.stream());
    assertThrows(IllegalStateException.class, () ->
      bookings.locked(() -> {
        throw new IllegalStateException("fixture request rollback during rebuild");
      })
    );
    assertEquals(
      "SENT",
      db.queryForObject("SELECT status FROM gpu_outbox WHERE reservation_id=?", String.class, id)
    );
    bookings.tick();
    assertEquals("CONFIRMED", state(id));
  }

  @Test
  void missingRequiredMetricsAreNotTreatedAsIdle() throws Exception {
    var g = new GpuTelemetry.Gpu(
      "GPU-DEMO-5090-00000000",
      0,
      "NVIDIA GeForce RTX 5090",
      32604,
      null,
      null,
      45,
      null,
      null
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        telemetry.store(new GpuTelemetry.Sample("demo-5090", now.get(), List.of(g), 1L), true)
      ).status
    );
    assertEquals("UNKNOWN", telemetry.latest().get(0).get("observation"));
  }

  String range(User user, String device, Instant from, int hours) {
    return (String) bookings
      .submitRange(
        user,
        device,
        from,
        from.plusSeconds(hours * 3600L),
        "长实验",
        UUID.randomUUID().toString(),
        NS
      )
      .get("id");
  }

  @Test
  void tenHourExperimentIsOneAtomicReservation() {
    String key = UUID.randomUUID().toString();
    var r = bookings.submitRange(owner, a, start, start.plusSeconds(36000), "10小时微调", key, NS);
    String id = (String) r.get("id");
    assertEquals(
      id,
      bookings
        .submitRange(owner, a, start, start.plusSeconds(36000), "10小时微调", key, NS)
        .get("id")
    );
    assertEquals(1, bookings.list(owner, false).size());
    bookings.tick();
    assertEquals("CONFIRMED", state(id));
    assertEquals(
      20,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_slot WHERE namespace=? AND booking_id=?",
        Integer.class,
        NS,
        id
      )
    );
    assertEquals(
      20,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=? AND reservation_id=?",
        Integer.class,
        NS,
        id
      )
    );
    assertEquals(10.0, bookings.detail(owner, id).get("duration_hours"));
    assertThrows(ApiException.class, () ->
      bookings.submitRange(owner, a, start, start.plusSeconds(39600), "10小时微调", key, NS)
    );
  }

  @Test
  void middleClosedOrUnpublishedTimeRejectsEntireRequest() {
    String middle = db.queryForObject(
      "SELECT id FROM gpu_slot WHERE namespace=? AND device_id=? ORDER BY start_at LIMIT 1 OFFSET 8",
      String.class,
      NS,
      a
    );
    resources.toggleSlot(admin, middle, false, NS);
    assertEquals(409, assertThrows(ApiException.class, () -> range(owner, a, start, 12)).status);
    assertEquals(
      0,
      db.queryForObject("SELECT COUNT(*) FROM gpu_reservation WHERE namespace=?", Integer.class, NS)
    );
    assertEquals(
      0,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
    db.update("DELETE FROM gpu_slot WHERE id=?", middle);
    assertEquals(409, assertThrows(ApiException.class, () -> range(owner, a, start, 12)).status);
  }

  @Test
  void overlappingIntervalsAndCrossCardClaimsRemainAtomic() {
    String first = range(owner, a, start, 12);
    String overlap = range(other, a, start.plusSeconds(5 * 3600), 12);
    bookings.tick();
    assertEquals("CONFIRMED", state(first));
    assertEquals("REJECTED", bookings.detail(other, overlap).get("status"));
    assertEquals(
      24,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_slot WHERE namespace=? AND status='BOOKED'",
        Integer.class,
        NS
      )
    );
    String otherCard = range(owner, b, start.plusSeconds(6 * 3600), 12);
    bookings.tick();
    assertEquals("REJECTED", state(otherCard));
    assertEquals(
      0,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_slot WHERE namespace=? AND device_id=? AND status='BOOKED'",
        Integer.class,
        NS,
        b
      )
    );
    String adjacent = range(other, a, start.plusSeconds(12 * 3600), 10);
    bookings.tick();
    assertEquals("CONFIRMED", bookings.detail(other, adjacent).get("status"));
  }

  @Test
  void crossMidnightAndBoundaryValidation() {
    Instant night = LocalDate.now(ZoneId.of("Asia/Shanghai"))
      .plusDays(1)
      .atTime(22, 0)
      .atZone(ZoneId.of("Asia/Shanghai"))
      .toInstant();
    String id = range(owner, a, night, 12);
    bookings.tick();
    assertEquals("CONFIRMED", state(id));
    assertEquals(night.plusSeconds(43200), bookings.detail(owner, id).get("end_at"));
    assertThrows(ApiException.class, () -> range(other, b, start, 169));
    assertThrows(ApiException.class, () -> range(other, b, start.plusSeconds(60), 10));
  }

  @Test
  void cancellingLongBookingReleasesAllWithoutTouchingNewOwner() {
    String id = range(owner, a, start, 10);
    bookings.tick();
    bookings.cancel(owner, id, false, "", NS);
    assertEquals(
      0,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
    String next = range(other, a, start, 10);
    bookings.tick();
    bookings.cancel(owner, id, false, "", NS);
    assertEquals(
      20,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_slot WHERE namespace=? AND booking_id=?",
        Integer.class,
        NS,
        next
      )
    );
  }

  @Test
  void redisRecoveryRestoresEverySegmentOfLongBooking() {
    String id = range(owner, a, start, 10);
    bookings.tick();
    try (
      var c = redis.scan(
        ScanOptions.scanOptions()
          .match(NS + "gpu:booking:*")
          .count(100)
          .build()
      )
    ) {
      var keys = new ArrayList<String>();
      c.forEachRemaining(keys::add);
      redis.delete(keys);
    }
    bookings.tick();
    for (var slot : bookings.footprint(bookings.reservation(id))) {
      assertEquals(id, redis.opsForValue().get(bookings.slotKey((String) slot.get("id"))));
      assertEquals(
        id,
        redis.opsForValue().get(bookings.claimKey(owner.id, bookings.instant(slot.get("start_at"))))
      );
    }
  }

  @Test
  void extensionRetainsIdentityAndConflictPreservesOriginal() {
    String id = range(owner, a, start, 4);
    bookings.tick();
    bookings.extend(owner, id, start.plusSeconds(14400), start.plusSeconds(36000), NS);
    assertEquals(10.0, bookings.detail(owner, id).get("duration_hours"));
    assertEquals(1, bookings.list(owner, false).size());
    assertEquals(
      20,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=? AND reservation_id=?",
        Integer.class,
        NS,
        id
      )
    );
    bookings.extend(owner, id, start.plusSeconds(14400), start.plusSeconds(36000), NS);
    String conflict = range(other, a, start.plusSeconds(36000), 2);
    bookings.tick();
    assertEquals("CONFIRMED", bookings.detail(other, conflict).get("status"));
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        bookings.extend(owner, id, start.plusSeconds(36000), start.plusSeconds(43200), NS)
      ).status
    );
    assertEquals(10.0, bookings.detail(owner, id).get("duration_hours"));
    assertEquals(
      20,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=? AND reservation_id=?",
        Integer.class,
        NS,
        id
      )
    );
  }

  @Test
  void extensionUserConflictRollsBackEveryNewClaim() {
    String id = range(owner, a, start, 4);
    bookings.tick();
    String otherCard = range(owner, b, start.plusSeconds(6 * 3600), 2);
    bookings.tick();
    assertEquals("CONFIRMED", state(otherCard));
    assertThrows(ApiException.class, () ->
      bookings.extend(owner, id, start.plusSeconds(14400), start.plusSeconds(36000), NS)
    );
    assertEquals(4.0, bookings.detail(owner, id).get("duration_hours"));
    assertEquals(
      8,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_slot WHERE namespace=? AND booking_id=?",
        Integer.class,
        NS,
        id
      )
    );
    assertEquals(
      8,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=? AND reservation_id=?",
        Integer.class,
        NS,
        id
      )
    );
  }

  @Test
  void finishingEarlyReleasesFutureAndClosesPast() {
    String id = range(owner, a, start, 12);
    bookings.tick();
    now.set(start.plusSeconds(3 * 3600 + 60));
    bookings.usage(owner, id, "USED", NS);
    assertEquals("COMPLETED", state(id));
    assertEquals(now.get(), bookings.detail(owner, id).get("finished_at"));
    assertEquals(
      0,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
    assertEquals(
      17,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_reservation_slot m JOIN gpu_slot s ON s.id=m.slot_id WHERE m.reservation_id=? AND s.status='OPEN'",
        Integer.class,
        id
      )
    );
    assertEquals(
      7,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_reservation_slot m JOIN gpu_slot s ON s.id=m.slot_id WHERE m.reservation_id=? AND s.status='CLOSED'",
        Integer.class,
        id
      )
    );
  }

  @Test
  void availabilityShowsMergedWindowsAndMyOtherBookings() {
    String id = range(owner, a, start, 10);
    bookings.tick();
    var availability = resources.availability(owner, b);
    var windows = (List<Map<String, Object>>) availability.get("windows");
    assertEquals("USER_BOOKED", windows.get(0).get("status"));
    assertEquals(start.plusSeconds(36000), windows.get(0).get("end_at"));
    assertEquals(2, windows.size());
  }

  @Test
  void concurrentPartiallyOverlappingLongReservationsHaveOneWinner() throws Exception {
    var pool = Executors.newFixedThreadPool(2);
    String[] ids = new String[2];
    try {
      var tasks = pool.invokeAll(
        List.<Callable<String>>of(
          () -> range(owner, a, start, 10),
          () -> range(other, a, start.plusSeconds(5 * 3600), 10)
        )
      );
      ids[0] = tasks.get(0).get();
      ids[1] = tasks.get(1).get();
    } finally {
      pool.shutdownNow();
    }
    bookings.tick();
    assertEquals(
      1,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_reservation WHERE namespace=? AND status='CONFIRMED'",
        Integer.class,
        NS
      )
    );
    assertEquals(
      20,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_slot WHERE namespace=? AND status='BOOKED'",
        Integer.class,
        NS
      )
    );
  }

  @ParameterizedTest
  @ValueSource(ints = { 100, 500 })
  void concurrentCompetitorsProduceOneConfirmedReservation(int requests) throws Exception {
    var contenders = new ArrayList<User>();
    for (int i = 0; i < requests; i++) contenders.add(user(0));
    var pool = Executors.newFixedThreadPool(40);
    long started = System.nanoTime();
    try {
      var work = new ArrayList<Callable<String>>();
      for (User u : contenders) work.add(() -> submit(u, slot(a)));
      for (var f : pool.invokeAll(work)) assertNotNull(f.get());
    } finally {
      pool.shutdownNow();
    }
    for (int i = 0; i < 20; i++) bookings.tick();
    int confirmed = db.queryForObject(
      "SELECT COUNT(*) FROM gpu_reservation WHERE namespace=? AND status='CONFIRMED'",
      Integer.class,
      NS
    );
    assertEquals(1, confirmed);
    assertEquals(
      requests - 1,
      db.queryForObject(
        "SELECT COUNT(*) FROM gpu_reservation WHERE namespace=? AND status='REJECTED'",
        Integer.class,
        NS
      )
    );
    assertEquals(
      1,
      db.queryForObject("SELECT COUNT(*) FROM gpu_user_claim WHERE namespace=?", Integer.class, NS)
    );
    System.out.println(
      "M5_CONCURRENCY requests=" +
        requests +
        " confirmed=" +
        confirmed +
        " elapsedMs=" +
        (System.nanoTime() - started) / 1000000
    );
  }
}
