package com.researchhub.community;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.user.*;
import java.time.Instant;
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
  properties = { "management.health.mail.enabled=false" }
)
class AttendanceIntegrationTest {

  static final String NS = "researchhub:test:attendance:" + UUID.randomUUID() + ":";

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("app.redis-prefix", () -> NS);
  }

  @Autowired
  AttendanceService attendance;

  @Autowired
  CommunityActivity activity;

  @Autowired
  CommunityService community;

  @Autowired
  JdbcTemplate db;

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

  @MockitoSpyBean
  CommunityClock clock;

  @MockitoBean
  JavaMailSender mail;

  final List<Long> ids = new ArrayList<>();
  User alice, bob, admin;

  @BeforeEach
  void setup() {
    at("2026-12-05T01:00:00Z");
    String hash = passwords.encode("attendance-fixture-password");
    alice = user("Alice", 0, hash);
    bob = user("Bob", 0, hash);
    admin = user("Admin", 1, hash);
  }

  User user(String name, int role, String hash) {
    var u = new User();
    u.email = "attendance-it-" + UUID.randomUUID() + "@example.org";
    u.nickname = name;
    u.role = role;
    u.status = 1;
    u.authVersion = 0L;
    u.passwordHash = hash;
    users.insert(u);
    ids.add(u.id);
    return u;
  }

  void at(String value) {
    doReturn(Instant.parse(value)).when(clock).now();
  }

  AttendanceService.Location located() {
    return new AttendanceService.Location(
      "AVAILABLE",
      31.2304,
      121.4737,
      18.5,
      clock.now().toString(),
      null,
      null
    );
  }

  AttendanceService.Location unavailable(String reason) {
    return new AttendanceService.Location(
      "UNAVAILABLE",
      null,
      null,
      null,
      null,
      "PERMISSION_DENIED",
      reason
    );
  }

  AttendanceService.Punch command(
    String action,
    long version,
    Long session,
    AttendanceService.Location location
  ) {
    return new AttendanceService.Punch(action, version, session, location, true);
  }

  Map<String, Object> punch(String action, long version, Long session) {
    return attendance.punch(
      alice,
      command(action, version, session, located()),
      UUID.randomUUID().toString(),
      "attendance-test"
    );
  }

  long activeId(Map<String, Object> value) {
    return ((Number) ((Map<?, ?>) value.get("activeSession")).get("id")).longValue();
  }

  long count(String table) {
    return community.count("SELECT COUNT(*) FROM " + table + " WHERE namespace=?", NS);
  }

  HttpHeaders headers(User user) {
    var response = new MockHttpServletResponse();
    auth.loginPassword(
      user.email,
      "attendance-fixture-password",
      "attendance-test-" + UUID.randomUUID(),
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
    return h;
  }

  @AfterEach
  void cleanup() {
    for (String table : List.of(
      "attendance_event",
      "attendance_session",
      "attendance_state",
      "community_audit",
      "community_projection",
      "community_checkin"
    ))
      db.update("DELETE FROM " + table + " WHERE namespace=?", NS);
    for (long id : ids) {
      db.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", id, id);
      users.deleteById(id);
    }
    Set<String> keys = redis.keys(NS + "*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
  }

  @Test
  void multipleSegmentsAccumulateAndAlternateWithoutDailyLimit() {
    var first = punch("IN", 0, null);
    long session = activeId(first);
    assertEquals("IN", first.get("state"));
    at("2026-12-05T02:00:00Z");
    var out = punch("OUT", 1, session);
    assertEquals(3600000L, out.get("totalMillis"));
    at("2026-12-05T02:30:00Z");
    var second = punch("IN", 2, null);
    at("2026-12-05T04:00:00Z");
    var result = punch("OUT", 3, activeId(second));
    assertEquals("OUT", result.get("state"));
    assertEquals(4L, result.get("version"));
    assertEquals(9000000L, result.get("totalMillis"));
    assertNull(result.get("activeSession"));
    assertEquals(2, ((List<?>) result.get("sessions")).size());
    assertEquals(4, count("attendance_event"));
    assertEquals(1, count("community_checkin"));
    assertEquals(
      "ATTENDANCE",
      db.queryForObject("SELECT source FROM community_checkin WHERE namespace=?", String.class, NS)
    );
  }

  @Test
  void checkedInStateOnlyAllowsCheckoutAndStaleVersionCannotMutate() {
    var first = punch("IN", 0, null);
    long session = activeId(first);
    assertEquals(409, assertThrows(ApiException.class, () -> punch("IN", 1, null)).status);
    assertEquals(409, assertThrows(ApiException.class, () -> punch("OUT", 0, session)).status);
    assertEquals(409, assertThrows(ApiException.class, () -> punch("OUT", 1, session + 1)).status);
    assertEquals(1, count("attendance_event"));
    assertEquals("IN", attendance.mine(alice, null, "", 20).get("state"));
  }

  @Test
  void sameIntentReplayWorksAfterLocationAgesAndDoesNotCloseNewSession() {
    var input = command("IN", 0, null, located());
    String key = UUID.randomUUID().toString();
    var first = attendance.punch(alice, input, key, "test");
    long old = activeId(first);
    at("2026-12-05T02:00:00Z");
    var checkout = command("OUT", 1, old, located());
    String outKey = UUID.randomUUID().toString();
    attendance.punch(alice, checkout, outKey, "test");
    at("2026-12-05T03:00:00Z");
    var replay = attendance.punch(alice, input, key, "test");
    assertEquals(true, ((Map<?, ?>) replay.get("recorded")).get("replayed"));
    assertEquals("OUT", replay.get("state"));
    long current = activeId(punch("IN", 2, null));
    var oldReplay = attendance.punch(alice, checkout, outKey, "test");
    assertEquals(current, activeId(oldReplay));
    assertEquals("IN", oldReplay.get("state"));
    assertEquals(3, count("attendance_event"));
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        attendance.punch(alice, command("IN", 3, null, located()), key, "test")
      ).status
    );
  }

  @Test
  void parallelCheckinsCreateOneOpenSession() throws Exception {
    race("IN", 0, null);
    assertEquals(1, count("attendance_session"));
    assertEquals(1, count("attendance_event"));
  }

  @Test
  void parallelCheckoutsCloseOnce() throws Exception {
    long session = activeId(punch("IN", 0, null));
    at("2026-12-05T02:00:00Z");
    race("OUT", 1, session);
    assertEquals(2, count("attendance_event"));
    assertEquals(3600000L, attendance.mine(alice, null, "", 20).get("totalMillis"));
  }

  void race(String action, long version, Long session) throws Exception {
    var pool = Executors.newFixedThreadPool(10);
    int successes = 0;
    try {
      var work = new ArrayList<Future<Boolean>>();
      for (int i = 0; i < 30; i++) work.add(
        pool.submit(() -> {
          try {
            punch(action, version, session);
            return true;
          } catch (ApiException e) {
            assertEquals(409, e.status);
            return false;
          }
        })
      );
      for (var item : work) if (item.get(20, TimeUnit.SECONDS)) successes++;
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, successes);
  }

  @Test
  void sameRequestConcurrentRetriesProduceOneEvent() throws Exception {
    String key = UUID.randomUUID().toString();
    var body = command("IN", 0, null, located());
    var pool = Executors.newFixedThreadPool(8);
    try {
      var work = new ArrayList<Future<?>>();
      for (int i = 0; i < 20; i++) work.add(
        pool.submit(() -> attendance.punch(alice, body, key, "test"))
      );
      for (var item : work) item.get(20, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertEquals(1, count("attendance_event"));
    assertEquals(1, count("attendance_session"));
  }

  @Test
  void crossMidnightUsesShanghaiBoundariesWithoutInventingCheckout() {
    at("2026-12-31T15:00:00Z");
    long session = activeId(punch("IN", 0, null));
    at("2026-12-31T17:30:00Z");
    assertEquals(3600000L, attendance.mine(alice, "2026-12-31", "", 20).get("totalMillis"));
    assertEquals(5400000L, attendance.mine(alice, "2027-01-01", "", 20).get("totalMillis"));
    assertEquals("IN", attendance.mine(alice, null, "", 20).get("state"));
    assertEquals(409, assertThrows(ApiException.class, () -> punch("IN", 1, null)).status);
    var out = punch("OUT", 1, session);
    assertEquals(5400000L, out.get("totalMillis"));
    assertEquals(3600000L, attendance.mine(alice, "2026-12-31", "", 20).get("totalMillis"));
    assertEquals(2, count("community_checkin"));
    assertEquals(2, activity.calendar(alice, "2027-01").get("streak"));
  }

  @Test
  void ongoingTimeAndCompletedTimeNeverOverlap() {
    long first = activeId(punch("IN", 0, null));
    at("2026-12-05T02:00:00Z");
    punch("OUT", 1, first);
    at("2026-12-05T03:00:00Z");
    punch("IN", 2, null);
    at("2026-12-05T03:30:00Z");
    var result = attendance.mine(alice, null, "", 20);
    assertEquals(3600000L, result.get("completedMillis"));
    assertEquals(1800000L, result.get("runningMillis"));
    assertEquals(5400000L, result.get("totalMillis"));
  }

  @Test
  void locationFailureNeedsReasonAndRemainsClearlyUnavailable() {
    var in = attendance.punch(
      alice,
      command("IN", 0, null, unavailable("设备拒绝了定位权限")),
      UUID.randomUUID().toString(),
      "test"
    );
    var event = (Map<?, ?>) ((Map<?, ?>) ((List<?>) in.get("sessions")).get(0)).get("checkIn");
    var location = (Map<?, ?>) event.get("location");
    assertEquals("UNAVAILABLE", location.get("status"));
    assertNull(location.get("latitude"));
    assertEquals("设备拒绝了定位权限", location.get("reason"));
    var out = attendance.punch(
      alice,
      command("OUT", 1, activeId(in), unavailable("室内无法获取定位")),
      UUID.randomUUID().toString(),
      "test"
    );
    assertEquals("OUT", out.get("state"));
  }

  @Test
  void missingConsentMissingReasonAndMixedFakeCoordinatesAreRejected() {
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        attendance.punch(
          alice,
          command("IN", 0, null, unavailable(" ")),
          UUID.randomUUID().toString(),
          "test"
        )
      ).status
    );
    var mixed = new AttendanceService.Location(
      "UNAVAILABLE",
      31d,
      121d,
      null,
      null,
      "TIMEOUT",
      "定位超时"
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        attendance.punch(alice, command("IN", 0, null, mixed), UUID.randomUUID().toString(), "test")
      ).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        attendance.punch(
          alice,
          new AttendanceService.Punch("IN", 0, null, located(), false),
          UUID.randomUUID().toString(),
          "test"
        )
      ).status
    );
    assertEquals(0, count("attendance_state"));
    assertEquals(0, count("attendance_event"));
  }

  @Test
  void invalidExpiredAndFutureLocationsCannotBecomeAttendanceTime() {
    for (var geo : List.of(
      new AttendanceService.Location("AVAILABLE", 91d, 0d, 10d, clock.now().toString(), null, null),
      new AttendanceService.Location(
        "AVAILABLE",
        0d,
        181d,
        10d,
        clock.now().toString(),
        null,
        null
      ),
      new AttendanceService.Location(
        "AVAILABLE",
        0d,
        0d,
        Double.NaN,
        clock.now().toString(),
        null,
        null
      ),
      new AttendanceService.Location(
        "AVAILABLE",
        0d,
        0d,
        10d,
        clock.now().minusSeconds(301).toString(),
        null,
        null
      ),
      new AttendanceService.Location(
        "AVAILABLE",
        0d,
        0d,
        10d,
        clock.now().plusSeconds(61).toString(),
        null,
        null
      )
    ))
      assertEquals(
        400,
        assertThrows(ApiException.class, () ->
          attendance.punch(alice, command("IN", 0, null, geo), UUID.randomUUID().toString(), "test")
        ).status
      );
    assertEquals(0, count("attendance_session"));
  }

  @Test
  void serverTimestampIsAuthoritativeAndDeviceSamplingTimeIsSeparate() {
    var geo = new AttendanceService.Location(
      "AVAILABLE",
      31d,
      121d,
      20d,
      clock.now().minusSeconds(30).toString(),
      null,
      null
    );
    var result = attendance.punch(
      alice,
      command("IN", 0, null, geo),
      UUID.randomUUID().toString(),
      "test"
    );
    var event = (Map<?, ?>) ((Map<?, ?>) ((List<?>) result.get("sessions")).get(0)).get("checkIn");
    assertEquals(clock.now().toString(), event.get("at"));
    assertEquals(geo.capturedAt(), ((Map<?, ?>) event.get("location")).get("capturedAt"));
  }

  @Test
  void clockMovingBackwardsDoesNotCreateNegativeSessions() {
    long session = activeId(punch("IN", 0, null));
    at("2026-12-05T02:00:00Z");
    punch("OUT", 1, session);
    at("2026-12-05T01:30:00Z");
    assertEquals(503, assertThrows(ApiException.class, () -> punch("IN", 2, null)).status);
    assertEquals(2, count("attendance_event"));
  }

  @Test
  void legacyDailyCheckinDoesNotInventLocationOrDuration() {
    activity.checkin(alice);
    at("2026-12-05T03:00:00Z");
    var old = attendance.mine(alice, null, "", 20);
    assertEquals(0L, old.get("totalMillis"));
    assertEquals(1, ((List<?>) old.get("legacyCheckins")).size());
    assertTrue(((List<?>) old.get("sessions")).isEmpty());
    long session = activeId(punch("IN", 0, null));
    at("2026-12-05T04:00:00Z");
    var out = punch("OUT", 1, session);
    assertEquals(3600000L, out.get("totalMillis"));
    assertEquals(1, ((List<?>) out.get("legacyCheckins")).size());
  }

  @Test
  void sessionPaginationKeepsWholeDayTotals() {
    for (int i = 0; i < 3; i++) {
      at("2026-12-05T0" + i * 2 + ":00:00Z");
      long version = i * 2;
      long session = activeId(punch("IN", version, null));
      at("2026-12-05T0" + (i * 2 + 1) + ":00:00Z");
      punch("OUT", version + 1, session);
    }
    var first = attendance.mine(alice, null, "", 1);
    assertEquals(10800000L, first.get("totalMillis"));
    String before = first.get("nextCursor").toString();
    assertFalse(before.isEmpty());
    var second = attendance.mine(alice, null, before, 1);
    assertEquals(10800000L, second.get("totalMillis"));
    assertNotEquals(
      ((Map<?, ?>) ((List<?>) first.get("sessions")).get(0)).get("id"),
      ((Map<?, ?>) ((List<?>) second.get("sessions")).get(0)).get("id")
    );
  }

  @Test
  void administratorCanSeeMemberLocationButOrdinaryMembersCannot() {
    punch("IN", 0, null);
    var detail = attendance.member(admin, alice.id, null, "", 20);
    assertEquals(1, ((List<?>) detail.get("sessions")).size());
    assertEquals(
      403,
      assertThrows(ApiException.class, () -> attendance.member(bob, alice.id, null, "", 20)).status
    );
    var bobHeaders = headers(bob);
    assertEquals(
      HttpStatus.FORBIDDEN,
      http
        .exchange(
          "/api/admin/attendance/members/" + alice.id,
          HttpMethod.GET,
          new HttpEntity<>(bobHeaders),
          Map.class
        )
        .getStatusCode()
    );
    var mine = http.exchange(
      "/api/attendance/me?userId=" + alice.id,
      HttpMethod.GET,
      new HttpEntity<>(bobHeaders),
      Map.class
    );
    assertEquals(HttpStatus.OK, mine.getStatusCode());
    assertTrue(((List<?>) mine.getBody().get("sessions")).isEmpty());
    var report = attendance.administration(admin, null, alice.email, 1, 20);
    assertEquals(1L, report.get("total"));
    var row = (Map<?, ?>) ((List<?>) report.get("items")).get(0);
    assertNotNull(row.get("latestEvent"));
  }

  @Test
  void httpWritesRequireCsrfAndRejectUnknownClockAndIdentityFields() {
    var headers = headers(alice);
    headers.set("Idempotency-Key", UUID.randomUUID().toString());
    var body = new LinkedHashMap<String, Object>();
    body.put("action", "IN");
    body.put("expectedVersion", 0);
    body.put("location", located());
    body.put("locationConsent", true);
    body.put("occurredAt", "2000-01-01T00:00:00Z");
    assertEquals(
      HttpStatus.BAD_REQUEST,
      http
        .exchange(
          "/api/attendance/punch",
          HttpMethod.POST,
          new HttpEntity<>(body, headers),
          Map.class
        )
        .getStatusCode()
    );
    body.remove("occurredAt");
    headers.remove("X-CSRF-Token");
    assertEquals(
      HttpStatus.FORBIDDEN,
      http
        .exchange(
          "/api/attendance/punch",
          HttpMethod.POST,
          new HttpEntity<>(body, headers),
          Map.class
        )
        .getStatusCode()
    );
    assertEquals(
      HttpStatus.UNAUTHORIZED,
      http.getForEntity("/api/attendance/me", Map.class).getStatusCode()
    );
    assertEquals(0, count("attendance_event"));
  }

  @Test
  void disabledMemberCannotPunchAndBadDatesAreRejected() {
    db.update("UPDATE app_user SET status=0 WHERE id=?", alice.id);
    assertEquals(403, assertThrows(ApiException.class, () -> punch("IN", 0, null)).status);
    assertEquals(
      400,
      assertThrows(ApiException.class, () -> attendance.mine(bob, "2027-01-01", "", 20)).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () -> attendance.mine(bob, "not-a-date", "", 20)).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () -> attendance.mine(bob, null, "", 500)).status
    );
  }
}
