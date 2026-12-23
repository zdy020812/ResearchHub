package com.researchhub.community;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.user.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.*;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.*;

@SpringBootTest(
  webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = { "management.health.mail.enabled=false" }
)
class CommunityIntegrationTest {

  static final String NS = "researchhub:test:community:" + UUID.randomUUID() + ":";
  static final Path STORAGE;

  static {
    try {
      STORAGE = Files.createTempDirectory("researchhub-community-test-");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry p) {
    p.add("app.redis-prefix", () -> NS);
    p.add("app.community-storage-root", () -> STORAGE.toString());
  }

  @Autowired
  CommunityService posts;

  @Autowired
  CommunityActivity activity;

  @Autowired
  CommunityImages images;

  @MockitoSpyBean
  CommunityProjection projection;

  @MockitoSpyBean
  CommunityClock clock;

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

  @MockitoBean
  JavaMailSender mail;

  final List<Long> memberIds = new ArrayList<>();
  User alice, bob, charlie, admin;

  @BeforeEach
  void setup() {
    doReturn(Instant.parse("2026-12-05T10:00:00Z")).when(clock).now();
    String hash = passwords.encode("community-fixture-password");
    alice = member("Alice", 0, hash);
    bob = member("Bob", 0, hash);
    charlie = member("Charlie", 0, hash);
    admin = member("Admin", 1, hash);
  }

  User member(String name, int role, String hash) {
    var u = new User();
    u.email = "community-it-" + UUID.randomUUID() + "@example.org";
    u.nickname = name;
    u.role = role;
    u.status = 1;
    u.authVersion = 0L;
    u.passwordHash = hash;
    users.insert(u);
    memberIds.add(u.id);
    return u;
  }

  @AfterEach
  void cleanup() throws Exception {
    for (String table : List.of(
      "community_audit",
      "community_image",
      "community_projection",
      "community_visit",
      "community_checkin",
      "community_follow",
      "community_comment",
      "community_reaction",
      "community_publication",
      "community_post"
    ))
      db.update("DELETE FROM " + table + " WHERE namespace=?", NS);
    for (Long id : memberIds) {
      db.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", id, id);
      users.deleteById(id);
    }
    Set<String> keys = redis.keys(NS + "*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
    try (var files = Files.list(STORAGE)) {
      for (Path file : files.toList()) Files.deleteIfExists(file);
    }
  }

  @AfterAll
  static void removeStorage() throws Exception {
    Files.deleteIfExists(STORAGE);
  }

  CommunityService.Edit edit(String title, String body, String visibility, long revision) {
    return new CommunityService.Edit(
      title,
      body,
      List.of("RAG", "排障"),
      visibility,
      visibility.equals("PUBLIC"),
      revision
    );
  }

  Map<String, Object> create(User user, String title) {
    return posts.create(
      user,
      edit(title, "# " + title + "\n正文与复现方法。", "PUBLIC", 1),
      UUID.randomUUID().toString(),
      "community-test"
    );
  }

  long id(Map<String, Object> post) {
    return ((Number) post.get("id")).longValue();
  }

  long version(Map<String, Object> post) {
    return ((Number) post.get("revision")).longValue();
  }

  List<Map<String, Object>> list(User user, String mode) {
    return (List<Map<String, Object>>) posts.list(user, mode, "", "", "", null, 12).get("items");
  }

  HttpHeaders headers(User user) {
    var response = new MockHttpServletResponse();
    auth.loginPassword(
      user.email,
      "community-fixture-password",
      "community-test-" + UUID.randomUUID(),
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

  @Test
  void privateDraftIsOwnerOnlyEvenForAdminAndNeedsExplicitConsent() {
    var p = posts.create(
      alice,
      edit("私密", "private evidence", "PRIVATE", 1),
      UUID.randomUUID().toString(),
      "test"
    );
    long id = id(p);
    assertEquals("private evidence", posts.detail(alice, id).get("body"));
    assertEquals(404, assertThrows(ApiException.class, () -> posts.detail(bob, id)).status);
    assertEquals(404, assertThrows(ApiException.class, () -> posts.adminDetail(admin, id)).status);
    assertTrue(list(bob, "latest").isEmpty());
    assertTrue(((List<?>) posts.adminList(admin, 1, 15).get("items")).isEmpty());
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        posts.create(
          alice,
          new CommunityService.Edit("title", "body", List.of(), "PUBLIC", false, 1L),
          UUID.randomUUID().toString(),
          "test"
        )
      ).status
    );
  }

  @Test
  void createRetryIsIdempotentAndChangedBodyCannotReuseKey() {
    String key = UUID.randomUUID().toString();
    var input = edit("标题", "正文", "PUBLIC", 1);
    long id = id(posts.create(alice, input, key, "test"));
    assertEquals(id, id(posts.create(alice, input, key, "test")));
    assertEquals(1, posts.count("SELECT COUNT(*) FROM community_post WHERE namespace=?", NS));
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        posts.create(alice, edit("标题", "其他内容", "PUBLIC", 1), key, "test")
      ).status
    );
  }

  @Test
  void revisionAndOwnershipProtectEditDeleteAndWithdraw() {
    var p = create(alice, "笔记");
    long id = id(p);
    assertEquals(
      404,
      assertThrows(ApiException.class, () ->
        posts.edit(bob, id, edit("他人修改", "bad", "PUBLIC", 1), "test")
      ).status
    );
    var updated = posts.edit(alice, id, edit("改后标题", "新正文", "PUBLIC", 1), "test");
    assertEquals(2, version(updated));
    assertEquals(
      409,
      assertThrows(ApiException.class, () -> posts.delete(alice, id, 1, "test")).status
    );
    assertEquals("新正文", posts.detail(bob, id).get("body"));
    posts.delete(alice, id, 2, "test");
    assertEquals(404, assertThrows(ApiException.class, () -> posts.detail(alice, id)).status);
  }

  @Test
  void withdrawingImmediatelyFiltersWarmFeedFavoritesRankingCommentsLikesAndImages() throws Exception {
    posts.follow(bob, alice.id, true);
    String url = images.upload(alice, png()).get("url");
    var p = posts.create(
      alice,
      edit("公开图片", "# 方法\n![](" + url + ")", "PUBLIC", 1),
      UUID.randomUUID().toString(),
      "test"
    );
    long id = id(p);
    posts.reaction(bob, id, "LIKE", true);
    posts.reaction(bob, id, "FAVORITE", true);
    posts.comment(bob, id, "有帮助");
    assertEquals(1, list(bob, "following").size());
    assertEquals(1, list(bob, "hot").size());
    assertEquals(1, list(bob, "favorites").size());
    assertTrue(images.content(bob, url.substring(url.lastIndexOf('/') + 1)).exists());
    posts.withdraw(alice, id, 1, "test");
    assertTrue(list(bob, "following").isEmpty());
    assertTrue(list(bob, "hot").isEmpty());
    assertTrue(list(bob, "favorites").isEmpty());
    assertEquals(
      404,
      assertThrows(ApiException.class, () -> posts.comments(bob, id, 0, 20)).status
    );
    assertEquals(404, assertThrows(ApiException.class, () -> posts.likers(bob, id)).status);
    assertEquals(
      404,
      assertThrows(ApiException.class, () ->
        images.content(bob, url.substring(url.lastIndexOf('/') + 1))
      ).status
    );
    assertEquals("PRIVATE", posts.detail(alice, id).get("visibility"));
  }

  @Test
  void moderationRequiresAdminPublicPostReasonAndCurrentRevision() {
    var p = create(alice, "审核");
    long id = id(p);
    assertEquals(
      403,
      assertThrows(ApiException.class, () ->
        posts.moderate(bob, id, 1, true, "违规", "test")
      ).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () -> posts.moderate(admin, id, 1, true, " ", "test")).status
    );
    posts.moderate(admin, id, 1, true, "缺少必要来源", "test");
    assertEquals(404, assertThrows(ApiException.class, () -> posts.detail(bob, id)).status);
    assertEquals(true, posts.detail(alice, id).get("hidden"));
    assertEquals("缺少必要来源", posts.adminDetail(admin, id).get("moderation_reason"));
    var changed = posts.edit(alice, id, edit("已补来源", "新内容", "PUBLIC", 2), "test");
    assertEquals(true, changed.get("hidden"));
    posts.moderate(admin, id, 3, false, "已补充来源", "test");
    assertEquals(false, posts.detail(bob, id).get("hidden"));
    assertTrue(
      posts
        .auditLog(admin, id)
        .stream()
        .anyMatch(r -> r.get("action").equals("POST_RESTORE"))
    );
  }

  @Test
  void likesAndFavoritesArePersistentIdempotentFactsAndZsetIsReal() {
    long id = id(create(alice, "点赞"));
    posts.reaction(bob, id, "LIKE", true);
    posts.reaction(bob, id, "LIKE", true);
    posts.reaction(bob, id, "FAVORITE", true);
    assertEquals(1L, posts.detail(bob, id).get("likes"));
    assertEquals(1L, posts.detail(bob, id).get("favorites"));
    assertEquals(1, posts.likers(alice, id).size());
    assertNotNull(
      redis.opsForZSet().score(projection.key("LIKES", String.valueOf(id)), bob.id.toString())
    );
    posts.reaction(bob, id, "LIKE", false);
    posts.reaction(bob, id, "LIKE", false);
    assertEquals(0L, posts.detail(bob, id).get("likes"));
    assertTrue(posts.likers(alice, id).isEmpty());
    assertEquals(1, list(bob, "favorites").size());
  }

  @Test
  void concurrentRepeatedLikeCreatesOneFact() throws Exception {
    long id = id(create(alice, "并发"));
    var pool = Executors.newFixedThreadPool(12);
    try {
      var work = new ArrayList<Future<?>>();
      for (int i = 0; i < 50; i++) work.add(
        pool.submit(() -> posts.reaction(bob, id, "LIKE", true))
      );
      for (var future : work) future.get(30, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
    }
    assertEquals(
      1,
      posts.count(
        "SELECT COUNT(*) FROM community_reaction WHERE namespace=? AND post_id=? AND kind='LIKE'",
        NS,
        id
      )
    );
  }

  @Test
  void commentsArePlainTextPaginatedAndOnlyAuthorOrPublicModeratorCanDelete() {
    long id = id(create(alice, "讨论"));
    long comment = id(posts.comment(bob, id, "<script>不会执行</script>\n自己的经验"));
    posts.comment(charlie, id, "第二条");
    var page = posts.comments(alice, id, 0, 1);
    assertFalse(page.get("nextCursor").toString().isEmpty());
    assertEquals(1, ((List<?>) page.get("items")).size());
    assertEquals(
      404,
      assertThrows(ApiException.class, () -> posts.deleteComment(alice, comment, "test")).status
    );
    posts.deleteComment(bob, comment, "test");
    assertEquals(1L, posts.detail(alice, id).get("comments"));
    assertEquals(400, assertThrows(ApiException.class, () -> posts.comment(alice, id, " ")).status);
  }

  /** 图片评论和指定回复必须遵守附件独占绑定及公开笔记的读取权限。 */
  @Test
  @SuppressWarnings("unchecked")
  void imageCommentsAndRepliesAreOrderedScopedAndRevoked() throws Exception {
    long post = id(create(alice, "图文讨论"));
    long otherPost = id(create(alice, "另一篇笔记"));
    long target = id(posts.comment(alice, post, "请分享结果"));
    String first = images.upload(bob, png()).get("url");
    String second = images.upload(bob, png()).get("url");
    String firstId = first.substring(first.lastIndexOf('/') + 1);
    String secondId = second.substring(second.lastIndexOf('/') + 1);
    assertEquals(
      404,
      assertThrows(ApiException.class, () -> images.content(alice, firstId)).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        posts.comment(charlie, post, "", List.of(firstId), target)
      ).status
    );
    assertEquals(
      404,
      assertThrows(ApiException.class, () ->
        posts.comment(bob, otherPost, "", List.of(firstId), target)
      ).status
    );
    assertEquals(1L, posts.detail(alice, post).get("comments"));
    long reply = id(posts.comment(bob, post, "", List.of(secondId, firstId), target));
    var items = (List<Map<String, Object>>) posts.comments(alice, post, target, 1).get("items");
    assertEquals(reply, id(items.get(0)));
    assertEquals("", items.get(0).get("body"));
    assertEquals(List.of(second, first), items.get(0).get("images"));
    assertEquals(Map.of("id", target, "name", "Alice"), items.get(0).get("replyTo"));
    assertTrue(images.content(charlie, firstId).exists());
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        posts.comment(bob, post, "重复绑定", List.of(firstId), null)
      ).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        posts.create(
          bob,
          edit("复用评论图", "![](" + first + ")", "PUBLIC", 1),
          UUID.randomUUID().toString(),
          "test"
        )
      ).status
    );
    posts.deleteComment(alice, target, "test");
    items = (List<Map<String, Object>>) posts.comments(bob, post, 0, 20).get("items");
    assertEquals(1, items.size());
    assertNull(((Map<?, ?>) items.get(0).get("replyTo")).get("name"));
    assertEquals(
      404,
      assertThrows(ApiException.class, () ->
        posts.comment(bob, post, "失效目标", List.of(), target)
      ).status
    );
    // 活跃评论附件不属于孤立上传，即使经过一天也应保留。
    doReturn(clock.now().plusSeconds(90000)).when(clock).now();
    images.cleanup();
    assertTrue(images.content(charlie, firstId).exists());
    posts.withdraw(alice, post, 1, "test");
    assertEquals(404, assertThrows(ApiException.class, () -> images.content(bob, firstId)).status);
    images.cleanup();
    assertTrue(Files.exists(STORAGE.resolve(firstId + ".png")));
    posts.deleteComment(bob, reply, "test");
    assertEquals(404, assertThrows(ApiException.class, () -> images.content(bob, firstId)).status);
    images.cleanup();
    assertFalse(Files.exists(STORAGE.resolve(firstId + ".png")));
    assertFalse(Files.exists(STORAGE.resolve(secondId + ".png")));
  }

  @Test
  void followIsIdempotentSetIntersectionPersistsAndUnfollowFiltersWarmFeed() {
    assertEquals(
      400,
      assertThrows(ApiException.class, () -> posts.follow(alice, alice.id, true)).status
    );
    posts.follow(alice, charlie.id, true);
    posts.follow(bob, charlie.id, true);
    posts.follow(bob, alice.id, true);
    posts.follow(bob, alice.id, true);
    create(alice, "新动态");
    assertEquals(1, posts.common(alice, bob.id).size());
    assertTrue(
      redis
        .opsForSet()
        .isMember(projection.key("FOLLOW", alice.id.toString()), charlie.id.toString())
    );
    assertEquals(1, list(bob, "following").size());
    posts.follow(bob, alice.id, false);
    assertTrue(list(bob, "following").isEmpty());
    assertFalse(posts.profile(bob, alice.id).containsKey("email"));
  }

  @Test
  void feedCursorHandlesEqualTimesAndNewPostsWithoutRepeats() {
    posts.follow(bob, alice.id, true);
    for (int i = 0; i < 7; i++) create(alice, "同一秒笔记" + i);
    var first = posts.list(bob, "following", "", "", "", null, 3);
    var ids = new HashSet<Long>();
    for (var p : (List<Map<String, Object>>) first.get("items")) assertTrue(ids.add(id(p)));
    create(alice, "翻页时新发布");
    String cursor = first.get("nextCursor").toString();
    while (!cursor.isEmpty()) {
      var page = posts.list(bob, "following", cursor, "", "", null, 3);
      for (var p : (List<Map<String, Object>>) page.get("items")) assertTrue(ids.add(id(p)));
      cursor = page.get("nextCursor").toString();
    }
    assertEquals(7, ids.size());
    assertEquals(8, list(bob, "following").size());
    assertNotNull(redis.opsForZSet().size(projection.key("FEED", bob.id.toString())));
  }

  @Test
  void followBackfillsExistingPublicPostsButNotDrafts() {
    create(alice, "之前公开");
    posts.create(
      alice,
      edit("之前私密", "private", "PRIVATE", 1),
      UUID.randomUUID().toString(),
      "test"
    );
    posts.follow(bob, alice.id, true);
    assertEquals(1, list(bob, "following").size());
  }

  @Test
  void hotRankingUsesExplainedWeightsAndFiltersOldAndHiddenPosts() {
    long first = id(create(alice, "点赞2分")),
      second = id(create(alice, "收藏3分"));
    posts.reaction(bob, first, "LIKE", true);
    posts.reaction(bob, second, "FAVORITE", true);
    assertEquals(second, id(list(bob, "hot").get(0)));
    assertEquals(
      3d,
      redis
        .opsForZSet()
        .score(projection.key("HOT", clock.today().toString()), String.valueOf(second))
    );
    doReturn(Instant.parse("2026-12-13T10:00:00Z")).when(clock).now();
    assertTrue(list(bob, "hot").isEmpty());
  }

  @Test
  void allRedisCollectionsRebuildAfterNamespaceOnlyLoss() {
    posts.follow(bob, alice.id, true);
    long id = id(create(alice, "恢复"));
    posts.reaction(bob, id, "LIKE", true);
    activity.checkin(bob);
    activity.visit(bob);
    list(bob, "following");
    posts.likers(alice, id);
    activity.statistics(admin, 7);
    Set<String> keys = redis.keys(NS + "community:*");
    assertNotNull(keys);
    redis.delete(keys);
    assertEquals(1, list(bob, "following").size());
    assertEquals(1, posts.likers(alice, id).size());
    assertTrue((boolean) activity.calendar(bob, "2026-12").get("signedToday"));
    assertEquals(
      1L,
      activity.statistics(admin, 7).get("visitors") instanceof Map<?, ?> uv ? uv.get("value") : -1
    );
  }

  @Test
  void SQLFallbackWorksAndDurableProjectionWorkRepairsAfterCacheFailure() {
    posts.follow(bob, alice.id, true);
    long id = id(create(alice, "降级"));
    posts.reaction(bob, id, "LIKE", true);
    doReturn(false).when(projection).ensure(anyString(), anyString());
    assertEquals(1, list(bob, "following").size());
    assertEquals(1, posts.likers(alice, id).size());
    activity.checkin(bob);
    activity.visit(bob);
    assertEquals(true, activity.calendar(bob, "2026-12").get("signedToday"));
    var statistics = activity.statistics(admin, 7);
    assertEquals(false, ((Map<?, ?>) statistics.get("visitors")).get("approximate"));
    assertTrue(
      posts.count(
        "SELECT COUNT(*) FROM community_projection WHERE namespace=? AND dirty=TRUE",
        NS
      ) > 0
    );
    doCallRealMethod().when(projection).ensure(anyString(), anyString());
    projection.reconcile();
    assertEquals(
      0,
      posts.count("SELECT COUNT(*) FROM community_projection WHERE namespace=? AND dirty=TRUE", NS)
    );
  }

  @Test
  void checkinIsOnePerShanghaiDayAndConsecutiveAcrossMonthAndYear() {
    doReturn(Instant.parse("2026-12-30T16:01:00Z")).when(clock).now();
    activity.checkin(bob);
    assertEquals(false, activity.checkin(bob).get("created"));
    doReturn(Instant.parse("2026-12-31T16:01:00Z")).when(clock).now();
    var result = activity.checkin(bob);
    assertEquals("2027-01-01", result.get("today"));
    assertEquals(2, result.get("streak"));
    assertEquals(1, result.get("monthTotal"));
    assertEquals(true, redis.opsForValue().getBit(projection.key("SIGN", bob.id + "/2026-12"), 30));
    assertEquals(true, redis.opsForValue().getBit(projection.key("SIGN", bob.id + "/2027-01"), 0));
    doReturn(Instant.parse("2027-01-02T16:01:00Z")).when(clock).now();
    assertEquals(0, activity.calendar(bob, "2027-01").get("streak"));
  }

  @Test
  void checkinPreviousDayStreakRemainsUntilTodayEnds() {
    activity.checkin(bob);
    doReturn(Instant.parse("2026-12-06T10:00:00Z")).when(clock).now();
    var result = activity.calendar(bob, "2026-12");
    assertEquals(false, result.get("signedToday"));
    assertEquals(1, result.get("streak"));
    assertEquals(
      400,
      assertThrows(ApiException.class, () -> activity.calendar(bob, "2027-01")).status
    );
  }

  @Test
  void UVIsLoggedInOnlyDeduplicatedAcrossDaysAndStatisticsRejectsOrdinaryUsers() {
    activity.visit(alice);
    activity.visit(alice);
    activity.visit(bob);
    doReturn(Instant.parse("2026-12-06T10:00:00Z")).when(clock).now();
    activity.visit(alice);
    var stats = activity.statistics(admin, 7);
    assertEquals(2L, ((Map<?, ?>) stats.get("visitors")).get("value"));
    assertEquals(true, ((Map<?, ?>) stats.get("visitors")).get("approximate"));
    assertEquals(3, posts.count("SELECT COUNT(*) FROM community_visit WHERE namespace=?", NS));
    assertEquals(403, assertThrows(ApiException.class, () -> activity.statistics(bob, 7)).status);
    assertEquals(
      400,
      assertThrows(ApiException.class, () -> activity.statistics(admin, 365)).status
    );
    String key = projection.key("UV", "2026-12-06");
    assertEquals(1L, redis.opsForHyperLogLog().size(key));
  }

  @Test
  void publishedSearchTagsFavoritesAndAuthorFiltersRespectPrivacy() {
    create(alice, "RAG 环境修复");
    create(charlie, "别的笔记");
    posts.create(
      alice,
      edit("RAG 私密", "secret", "PRIVATE", 1),
      UUID.randomUUID().toString(),
      "test"
    );
    var result = posts.list(bob, "latest", "", "RAG", "排障", alice.id, 12);
    assertEquals(1, ((List<?>) result.get("items")).size());
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        posts.list(bob, "latest", "invalid", "", "", null, 12)
      ).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        posts.list(bob, "latest", "", "", "", null, 500)
      ).status
    );
  }

  @Test
  void imageUploadsReencodeAndNeverExposeAnotherAuthorsOrphan() throws Exception {
    String url = images.upload(alice, png()).get("url"),
      image = url.substring(url.lastIndexOf('/') + 1);
    assertTrue(images.content(alice, image).exists());
    assertEquals(404, assertThrows(ApiException.class, () -> images.content(bob, image)).status);
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        posts.create(
          bob,
          edit("偷图", "![](" + url + ")", "PUBLIC", 1),
          UUID.randomUUID().toString(),
          "test"
        )
      ).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        images.upload(
          alice,
          new MockMultipartFile(
            "file",
            "fake.png",
            "image/png",
            "bad".getBytes(StandardCharsets.UTF_8)
          )
        )
      ).status
    );
    assertEquals(0, posts.count("SELECT COUNT(*) FROM community_post WHERE namespace=?", NS));
  }

  MockMultipartFile png() throws Exception {
    var image = new BufferedImage(24, 16, BufferedImage.TYPE_INT_RGB);
    var bytes = new ByteArrayOutputStream();
    ImageIO.write(image, "png", bytes);
    return new MockMultipartFile("file", "fixture.png", "image/png", bytes.toByteArray());
  }

  @Test
  void imageOrphansExpireWithoutDeletingAttachedPublicImages() throws Exception {
    String orphan = images.upload(alice, png()).get("url"),
      attached = images.upload(alice, png()).get("url");
    posts.create(
      alice,
      edit("有图", "![](" + attached + ")", "PUBLIC", 1),
      UUID.randomUUID().toString(),
      "test"
    );
    doReturn(clock.now().plusSeconds(90000)).when(clock).now();
    images.cleanup();
    assertEquals(1, posts.count("SELECT COUNT(*) FROM community_image WHERE namespace=?", NS));
    assertEquals(
      404,
      assertThrows(ApiException.class, () ->
        images.content(alice, orphan.substring(orphan.lastIndexOf('/') + 1))
      ).status
    );
    assertTrue(images.content(bob, attached.substring(attached.lastIndexOf('/') + 1)).exists());
  }

  @Test
  void httpAuthCsrfUnknownFieldsAndAdminBoundariesAreEnforced() {
    assertEquals(
      HttpStatus.UNAUTHORIZED,
      http.getForEntity("/api/posts", Map.class).getStatusCode()
    );
    var h = headers(bob);
    var bad = new HttpHeaders();
    bad.putAll(h);
    bad.remove("X-CSRF-Token");
    assertEquals(
      HttpStatus.FORBIDDEN,
      http
        .exchange("/api/checkins", HttpMethod.POST, new HttpEntity<>(Map.of(), bad), Map.class)
        .getStatusCode()
    );
    assertEquals(
      HttpStatus.FORBIDDEN,
      http
        .exchange("/api/admin/statistics", HttpMethod.GET, new HttpEntity<>(h), Map.class)
        .getStatusCode()
    );
    h.set("Idempotency-Key", UUID.randomUUID().toString());
    assertEquals(
      HttpStatus.BAD_REQUEST,
      http
        .exchange(
          "/api/posts",
          HttpMethod.POST,
          new HttpEntity<>(
            Map.of("title", "标题", "body", "内容", "visibility", "PRIVATE", "authorId", alice.id),
            h
          ),
          Map.class
        )
        .getStatusCode()
    );
  }

  @Test
  void disablingAndReenablingAuthorFiltersWarmCacheAndRepairsMembershipProjections() {
    posts.follow(bob, alice.id, true);
    long id = id(create(alice, "账号状态"));
    posts.reaction(charlie, id, "LIKE", true);
    list(bob, "following");
    posts.likers(bob, id);
    var h = headers(admin);
    assertEquals(
      HttpStatus.OK,
      http
        .exchange(
          "/api/admin/users/" + alice.id + "/status",
          HttpMethod.PATCH,
          new HttpEntity<>(Map.of("enabled", false), h),
          Map.class
        )
        .getStatusCode()
    );
    assertTrue(list(bob, "following").isEmpty());
    assertTrue(list(bob, "hot").isEmpty());
    assertEquals(404, assertThrows(ApiException.class, () -> posts.detail(bob, id)).status);
    assertEquals(
      HttpStatus.OK,
      http
        .exchange(
          "/api/admin/users/" + alice.id + "/status",
          HttpMethod.PATCH,
          new HttpEntity<>(Map.of("enabled", true), h),
          Map.class
        )
        .getStatusCode()
    );
    assertEquals(1, list(bob, "following").size());
  }
}
