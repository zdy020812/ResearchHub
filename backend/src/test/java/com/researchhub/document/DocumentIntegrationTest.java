package com.researchhub.document;

import static com.researchhub.document.Documents.*;
import static org.junit.jupiter.api.Assertions.*;

import com.researchhub.ai.RagService;
import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.im.ImService;
import com.researchhub.user.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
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
import org.springframework.mock.web.*;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.*;

@SpringBootTest(
  webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = { "management.health.mail.enabled=false", "app.document-maintenance-delay=3600000" }
)
class DocumentIntegrationTest {

  static final String PREFIX = "researchhub:test:documents:" + UUID.randomUUID() + ":";
  static final Path STORAGE;

  static {
    try {
      STORAGE = Files.createTempDirectory("researchhub-document-test-");
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry r) {
    r.add("app.redis-prefix", () -> PREFIX);
    r.add("app.storage-root", () -> STORAGE.toString());
  }

  @Autowired
  DocumentService documents;

  @Autowired
  DocumentRepository repository;

  @Autowired
  RagService rag;

  @Autowired
  ImService im;

  @MockitoSpyBean
  DocumentCache cache;

  @Autowired
  DocumentMaintenance maintenance;

  @Autowired
  DocumentStorage storage;

  @Autowired
  UserMapper users;

  @Autowired
  JdbcTemplate jdbc;

  @Autowired
  StringRedisTemplate redis;

  @Autowired
  AuthService auth;

  @Autowired
  Passwords passwords;

  @Autowired
  TestRestTemplate http;

  @MockitoBean
  JavaMailSender mail;

  final List<Long> userIds = new ArrayList<>(),
    docIds = new CopyOnWriteArrayList<>();
  User owner, other, admin;

  @BeforeEach
  void setup() {
    String hash = passwords.encode("fixture-secret");
    owner = user(0, hash);
    other = user(0, hash);
    admin = user(1, hash);
  }

  User user(int role, String hash) {
    User user = new User();
    user.email = "m2-it-" + UUID.randomUUID() + "@example.org";
    user.nickname = "测试成员";
    user.role = role;
    user.status = 1;
    user.authVersion = 0L;
    user.passwordHash = hash;
    users.insert(user);
    userIds.add(user.id);
    return user;
  }

  Edit edit(String title, long revision) {
    return new Edit(title, "测试作者", 2026, "测试描述", List.of("RAG", "论文"), revision);
  }

  View upload(User user, String visibility, String title, String text) {
    View result = documents.upload(
      user,
      visibility,
      edit(title, 1),
      new MockMultipartFile(
        "file",
        title + ".md",
        "text/markdown",
        text.getBytes(StandardCharsets.UTF_8)
      ),
      "m2-test"
    );
    docIds.add(result.document().id());
    return result;
  }

  HttpHeaders headers(User user) {
    var response = new MockHttpServletResponse();
    auth.loginPassword(
      user.email,
      "fixture-secret",
      "m2-test-" + UUID.randomUUID(),
      false,
      response
    );
    HttpHeaders h = new HttpHeaders();
    List<String> cookies = new ArrayList<>();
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
  void cleanup() throws Exception {
    for (Long id : docIds) {
      jdbc.update("DELETE FROM document_cache_eviction WHERE document_id=?", id);
      jdbc.update("DELETE FROM document_favorite WHERE document_id=?", id);
      jdbc.update("DELETE FROM document_version WHERE document_id=?", id);
      jdbc.update("DELETE FROM document WHERE id=?", id);
      jdbc.update("DELETE FROM audit_log WHERE document_id=?", id);
    }
    for (Long id : userIds) {
      jdbc.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", id, id);
      users.deleteById(id);
    }
    try (var files = Files.list(STORAGE)) {
      for (Path file : files.toList()) {
        jdbc.update(
          "DELETE FROM document_file_cleanup WHERE object_key=?",
          file.getFileName().toString()
        );
        Files.deleteIfExists(file);
      }
    }
    Set<String> keys = redis.keys(PREFIX + "*");
    if (keys != null && !keys.isEmpty()) redis.delete(keys);
  }

  @AfterAll
  static void removeRoot() throws Exception {
    Files.deleteIfExists(STORAGE);
  }

  @Test
  void privateBodyAndMetadataStayOwnerOnlyIncludingAdminAndHotCache() {
    View document = upload(owner, "PRIVATE", "私人笔记", "# confidential");
    long id = document.document().id();
    assertEquals("私人笔记", documents.detail(owner, id).document().title());
    assertTrue(
      Math.abs(
        java.time.Duration.between(
          java.time.Instant.parse(document.document().createdAt()),
          java.time.Instant.now()
        ).toSeconds()
      ) < 60
    );
    assertTrue(redis.hasKey(cache.key(id, 1)));
    for (User intruder : List.of(other, admin)) {
      assertEquals(
        404,
        assertThrows(ApiException.class, () -> documents.detail(intruder, id)).status
      );
      assertEquals(
        404,
        assertThrows(ApiException.class, () -> documents.content(intruder, id)).status
      );
      for (String endpoint : List.of(
        "/api/documents/" + id,
        "/api/documents/" + id + "/content",
        "/api/documents/" + id + "/download"
      ))
        assertEquals(
          404,
          http
            .exchange(endpoint, HttpMethod.GET, new HttpEntity<>(headers(intruder)), String.class)
            .getStatusCode()
            .value()
        );
    }
    var bytes = http.exchange(
      "/api/documents/" + id + "/content",
      HttpMethod.GET,
      new HttpEntity<>(headers(owner)),
      byte[].class
    );
    assertEquals(200, bytes.getStatusCode().value());
    assertArrayEquals("# confidential".getBytes(StandardCharsets.UTF_8), bytes.getBody());
    assertTrue(bytes.getHeaders().getCacheControl().contains("no-store"));
  }

  /** 指定成员、切换名单及恢复全体公开时，资料库、原文、AI 选择和聊天分享采用同一权限。 */
  @Test
  void audienceChangesImmediatelyAcrossDocumentEntryPoints() {
    String title = "范围回归-" + UUID.randomUUID();
    String tag = "ACL-" + UUID.randomUUID().toString().substring(0, 12);
    View created = documents.upload(
      admin,
      "PUBLIC",
      new Edit(
        title,
        "",
        null,
        "",
        List.of(tag),
        1,
        new Audience("SELECTED", List.of(owner.id), 1)
      ),
      new MockMultipartFile(
        "file",
        "scope.md",
        "text/markdown",
        title.getBytes(StandardCharsets.UTF_8)
      ),
      "audience-test"
    );
    long id = created.document().id();
    docIds.add(id);
    assertEquals(List.of(owner.id), created.audience().memberIds());
    assertEquals(List.of(), documents.detail(owner, id).audience().memberIds());
    assertEquals(404, assertThrows(ApiException.class, () -> documents.detail(other, id)).status);
    assertEquals(404, assertThrows(ApiException.class, () -> documents.content(other, id)).status);
    assertEquals(0, documents.list(other, "public", title, "", false, 1, 12).total());
    assertFalse(documents.tags(other, "public").contains(tag));
    assertTrue(documents.tags(owner, "public").contains(tag));
    assertTrue(
      rag
        .documents(owner, "public")
        .stream()
        .anyMatch(row -> row.get("id").equals(id))
    );
    assertFalse(
      rag
        .documents(other, "public")
        .stream()
        .anyMatch(row -> row.get("id").equals(id))
    );
    assertEquals(1, im.shareOptions(owner, "DOCUMENT", title).size());
    assertTrue(im.shareOptions(other, "DOCUMENT", title).isEmpty());
    documents.favorite(owner, id, true);
    assertEquals(
      403,
      assertThrows(ApiException.class, () ->
        documents.editAudience(owner, id, new Audience("ALL", List.of(), 1), "test")
      ).status
    );
    assertEquals(
      400,
      assertThrows(ApiException.class, () ->
        documents.editAudience(admin, id, new Audience("SELECTED", List.of(), 1), "test")
      ).status
    );

    var originalFile = documents.content(owner, id);
    documents.editAudience(admin, id, new Audience("SELECTED", List.of(other.id), 1), "test");
    assertEquals(404, assertThrows(ApiException.class, () -> documents.detail(owner, id)).status);
    assertEquals(0, documents.list(owner, "public", title, "", true, 1, 12).total());
    assertTrue(im.shareOptions(owner, "DOCUMENT", title).isEmpty());
    assertFalse(
      rag
        .documents(owner, "public")
        .stream()
        .anyMatch(row -> row.get("id").equals(id))
    );
    assertEquals(originalFile, documents.content(other, id));
    assertEquals(List.of(other.id), documents.detail(admin, id).audience().memberIds());
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        documents.editAudience(admin, id, new Audience("ALL", List.of(), 1), "test")
      ).status
    );
    documents.editAudience(admin, id, new Audience("ALL", List.of(), 2), "test");
    assertTrue(documents.detail(owner, id).favorite());
    assertEquals(1, documents.detail(other, id).document().revision());
    assertEquals("ALL", documents.detail(other, id).audience().scope());
  }

  @Test
  void publicUnpublishRevokesReadersAndFavoritesImmediately() {
    View document = upload(admin, "PUBLIC", "公共资料", "# public");
    long id = document.document().id();
    assertEquals(
      403,
      assertThrows(ApiException.class, () ->
        upload(owner, "PUBLIC", "越权导入", "unauthorized")
      ).status
    );
    assertEquals(
      1,
      documents
        .list(other, "public", "", "", false, 1, 12)
        .items()
        .stream()
        .filter(d -> d.document().id() == id)
        .count()
    );
    documents.favorite(other, id, true);
    documents.favorite(other, id, true);
    assertTrue(documents.detail(other, id).favorite());
    assertEquals(
      403,
      assertThrows(ApiException.class, () ->
        documents.edit(other, id, edit("伪造", 1), "test")
      ).status
    );
    documents.published(admin, id, new Status(false, 1), "test");
    assertEquals(404, assertThrows(ApiException.class, () -> documents.detail(other, id)).status);
    assertEquals(404, assertThrows(ApiException.class, () -> documents.content(other, id)).status);
    assertEquals(
      0,
      documents
        .list(other, "public", "", "", true, 1, 12)
        .items()
        .stream()
        .filter(d -> d.document().id() == id)
        .count()
    );
    assertEquals("UNPUBLISHED", documents.detail(admin, id).document().status());
    documents.published(admin, id, new Status(true, 2), "test");
    assertTrue(documents.detail(other, id).favorite());
  }

  @Test
  void metadataEditVersionGuardsStaleRefillAndDeleteRemovesAccess() {
    View document = upload(owner, "PRIVATE", "原始标题", "# content");
    long id = document.document().id();
    documents.detail(owner, id);
    String old = redis.opsForValue().get(cache.key(id, 1));
    documents.edit(owner, id, edit("修改后标题", 1), "test");
    assertFalse(redis.hasKey(cache.key(id, 1)));
    // 模拟删除缓存后旧请求迟到回填；新请求必须用 MySQL 的新 revision，不能读到旧标题。
    redis.opsForValue().set(cache.key(id, 1), old);
    assertEquals("修改后标题", documents.detail(owner, id).document().title());
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        documents.edit(owner, id, edit("覆盖", 1), "test")
      ).status
    );
    documents.delete(owner, id, 2, "test");
    assertEquals(404, assertThrows(ApiException.class, () -> documents.content(owner, id)).status);
    assertEquals(
      0,
      documents
        .list(owner, "private", "", "", false, 1, 12)
        .items()
        .stream()
        .filter(d -> d.document().id() == id)
        .count()
    );
    assertTrue(
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_file_cleanup WHERE object_key=?",
        Long.class,
        repository.file(id).objectKey()
      ) > 0
    );
  }

  @Test
  void dedupIsOwnerAndVisibilityScopedAndRollbackLeavesNoExtraFile() throws Exception {
    upload(owner, "PRIVATE", "第一份", "same body");
    long before;
    try (var f = Files.list(STORAGE)) {
      before = f.count();
    }
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        upload(owner, "PRIVATE", "重复文件", "same body")
      ).status
    );
    try (var f = Files.list(STORAGE)) {
      assertEquals(before, f.count());
    }
    upload(other, "PRIVATE", "不同所有者", "same body");
    upload(admin, "PUBLIC", "公开范围", "same body");
  }

  @Test
  void invalidFormatsAndEncryptedOrFakePdfAreRejected() throws Exception {
    for (var file : List.of(
      new MockMultipartFile(
        "file",
        "attack.html",
        "text/html",
        "<script>alert(1)</script>".getBytes()
      ),
      new MockMultipartFile("file", "fake.pdf", "application/pdf", "%PDF-fake".getBytes()),
      new MockMultipartFile("file", "binary.md", "text/markdown", new byte[] { (byte) 0xff, 0 })
    )) {
      assertEquals(
        400,
        assertThrows(ApiException.class, () ->
          documents.upload(owner, "PRIVATE", edit("异常", 1), file, "test")
        ).status
      );
    }
    try (
      var pdf = new org.apache.pdfbox.pdmodel.PDDocument();
      var output = new java.io.ByteArrayOutputStream()
    ) {
      pdf.addPage(new org.apache.pdfbox.pdmodel.PDPage());
      pdf.save(output);
      View uploaded = documents.upload(
        owner,
        "PRIVATE",
        edit("PDF 校验", 1),
        new MockMultipartFile("file", "sample.pdf", "application/pdf", output.toByteArray()),
        "test"
      );
      docIds.add(uploaded.document().id());
      assertEquals(1, uploaded.document().pageCount());
      assertEquals("PDF", uploaded.document().format());
    }
  }

  @Test
  void missingIdsAreNegativelyCachedWithoutPoisoningOwnerAccess() {
    long id = Long.MAX_VALUE - 100;
    long before = ((Number) cache.stats().get("accessQueries")).longValue();
    for (int i = 0; i < 10; i++) assertEquals(
      404,
      assertThrows(ApiException.class, () -> documents.detail(owner, id)).status
    );
    assertEquals(1, ((Number) cache.stats().get("accessQueries")).longValue() - before);
    assertTrue(redis.getExpire(PREFIX + "cache:doc:missing:" + id) > 0);
    var document = upload(owner, "PRIVATE", "不受恶意访问影响", "body");
    assertThrows(ApiException.class, () -> documents.detail(other, document.document().id()));
    assertNotNull(documents.detail(owner, document.document().id()));
  }

  @Test
  void concurrentColdRequestsAndExpiryRebuildMetadataOnce() throws Exception {
    long id = upload(owner, "PRIVATE", "热点文档", "# hot").document().id();
    for (int round = 0; round < 2; round++) {
      redis.delete(cache.key(id, 1));
      long before = ((Number) cache.stats().get("metadataQueries")).longValue();
      ExecutorService pool = Executors.newFixedThreadPool(20);
      CountDownLatch go = new CountDownLatch(1);
      List<Future<View>> futures = new ArrayList<>();
      try {
        for (int i = 0; i < 50; i++) futures.add(
          pool.submit(() -> {
            go.await();
            return documents.detail(owner, id);
          })
        );
        go.countDown();
        for (var future : futures)
          assertEquals(id, future.get(10, TimeUnit.SECONDS).document().id());
      } finally {
        pool.shutdownNow();
      }
      assertEquals(1, ((Number) cache.stats().get("metadataQueries")).longValue() - before);
    }
    assertTrue(redis.getExpire(cache.key(id, 1)) >= 590);
    assertTrue(redis.getExpire(cache.key(id, 1)) <= 1200);
  }

  @Test
  void searchTagsFavoritesAndSqlParametersAreIsolated() {
    var mine = upload(owner, "PRIVATE", "Transformer 研究", "body");
    upload(other, "PRIVATE", "Transformer 私有", "other");
    documents.favorite(owner, mine.document().id(), true);
    assertEquals(1, documents.list(owner, "private", "Transformer", "RAG", true, 1, 12).total());
    assertEquals(0, documents.list(owner, "private", "' OR 1=1 --", "", false, 1, 12).total());
    assertEquals(
      403,
      assertThrows(ApiException.class, () ->
        documents.list(owner, "admin", "", "", false, 1, 12)
      ).status
    );
  }

  @Test
  void committedEvictionFailureIsRetriedWithoutExposingStaleMetadata() {
    long id = upload(owner, "PRIVATE", "重试缓存", "body").document().id();
    documents.detail(owner, id);
    org.mockito.Mockito.doThrow(
      new org.springframework.data.redis.RedisConnectionFailureException("injected test failure")
    )
      .doCallRealMethod()
      .when(cache)
      .evict(id, 1);
    documents.edit(owner, id, edit("新版本", 1), "test");
    assertTrue(redis.hasKey(cache.key(id, 1)));
    assertTrue(
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_cache_eviction WHERE document_id=?",
        Long.class,
        id
      ) > 0
    );
    assertEquals("新版本", documents.detail(owner, id).document().title());
    maintenance.retry();
    assertFalse(redis.hasKey(cache.key(id, 1)));
    assertEquals(
      0,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_cache_eviction WHERE document_id=?",
        Long.class,
        id
      )
    );
    String object = repository.file(id).objectKey();
    documents.delete(owner, id, 2, "test");
    maintenance.retry();
    assertFalse(Files.exists(STORAGE.resolve(object)));
  }

  @Test
  void multipartRoutesValidateMetadataAndRejectNormalUserPublicImport() {
    var parts = new org.springframework.util.LinkedMultiValueMap<String, Object>();
    var file = new org.springframework.core.io.ByteArrayResource(
      "# route test".getBytes(StandardCharsets.UTF_8)
    ) {
      @Override
      public String getFilename() {
        return "route.md";
      }
    };
    parts.add("file", file);
    HttpHeaders jsonHeaders = new HttpHeaders();
    jsonHeaders.setContentType(MediaType.APPLICATION_JSON);
    parts.add("metadata", new HttpEntity<>(edit("接口上传", 1), jsonHeaders));
    HttpHeaders h = headers(owner);
    h.setContentType(MediaType.MULTIPART_FORM_DATA);
    var created = http.exchange(
      "/api/documents",
      HttpMethod.POST,
      new HttpEntity<>(parts, h),
      View.class
    );
    assertEquals(201, created.getStatusCode().value());
    long id = created.getBody().document().id();
    docIds.add(id);
    assertEquals(owner.id, created.getBody().document().ownerId());
    assertEquals("PRIVATE", created.getBody().document().visibility());
    assertEquals(
      403,
      http
        .exchange("/api/admin/documents", HttpMethod.POST, new HttpEntity<>(parts, h), String.class)
        .getStatusCode()
        .value()
    );
    parts.set(
      "metadata",
      new HttpEntity<>(
        Map.of("title", "伪造", "revision", 1, "ownerId", admin.id, "visibility", "PUBLIC"),
        jsonHeaders
      )
    );
    assertEquals(
      400,
      http
        .exchange("/api/documents", HttpMethod.POST, new HttpEntity<>(parts, h), String.class)
        .getStatusCode()
        .value()
    );
    h.setContentType(MediaType.APPLICATION_JSON);
    assertEquals(
      400,
      http
        .exchange(
          "/api/documents?search=" + "x".repeat(101),
          HttpMethod.GET,
          new HttpEntity<>(h),
          String.class
        )
        .getStatusCode()
        .value()
    );
  }

  @Test
  void tagOptionsCoverAllPagesAndStayWithinLibraryVisibility() {
    long oldest = upload(owner, "PRIVATE", "最早文档", "oldest unique").document().id();
    for (int i = 0; i < 12; i++) upload(owner, "PRIVATE", "新文档" + i, "new unique " + i);
    documents.edit(
      owner,
      oldest,
      new Edit("最早文档", "", null, "", List.of("跨页标签", "RAG", "rag", "RAG"), 1),
      "test"
    );
    assertFalse(
      documents
        .list(owner, "private", "", "", false, 1, 12)
        .items()
        .stream()
        .anyMatch(v -> v.document().id() == oldest)
    );
    List<String> tags = documents.tags(owner, "private");
    assertTrue(tags.contains("跨页标签"));
    assertTrue(tags.contains("RAG"));
    assertTrue(tags.contains("rag"));
    assertEquals(1, tags.stream().filter("RAG"::equals).count());
    long otherId = upload(other, "PRIVATE", "其他人资料", "other unique").document().id();
    documents.edit(
      other,
      otherId,
      new Edit("其他人资料", "", null, "", List.of("他人私有标签"), 1),
      "test"
    );
    assertFalse(documents.tags(owner, "private").contains("他人私有标签"));
    assertFalse(documents.tags(admin, "private").contains("跨页标签"));
    long published = upload(admin, "PUBLIC", "公开文档", "public unique").document().id();
    documents.edit(
      admin,
      published,
      new Edit("公开文档", "", null, "", List.of("公开标签"), 1),
      "test"
    );
    long hidden = upload(admin, "PUBLIC", "下架资料", "hidden unique").document().id();
    documents.edit(
      admin,
      hidden,
      new Edit("下架资料", "", null, "", List.of("仅管理标签"), 1),
      "test"
    );
    documents.published(admin, hidden, new Status(false, 2), "test");
    assertTrue(documents.tags(owner, "public").contains("公开标签"));
    assertFalse(documents.tags(owner, "public").contains("仅管理标签"));
    assertTrue(documents.tags(admin, "admin").contains("仅管理标签"));
    documents.delete(owner, oldest, 2, "test");
    assertFalse(documents.tags(owner, "private").contains("跨页标签"));
  }

  @Test
  void tagEndpointsEnforceAuthenticationAndAdministratorScope() {
    var own = upload(owner, "PRIVATE", "私有文档", "private tag endpoint");
    assertEquals(
      401,
      http.getForEntity("/api/documents/tags", String.class).getStatusCode().value()
    );
    var response = http.exchange(
      "/api/documents/tags?scope=private",
      HttpMethod.GET,
      new HttpEntity<>(headers(owner)),
      String[].class
    );
    assertEquals(200, response.getStatusCode().value());
    assertTrue(Arrays.asList(response.getBody()).contains("RAG"));
    assertEquals(
      403,
      http
        .exchange(
          "/api/documents/tags?scope=admin",
          HttpMethod.GET,
          new HttpEntity<>(headers(owner)),
          String.class
        )
        .getStatusCode()
        .value()
    );
    assertEquals(
      403,
      http
        .exchange(
          "/api/admin/documents/tags",
          HttpMethod.GET,
          new HttpEntity<>(headers(owner)),
          String.class
        )
        .getStatusCode()
        .value()
    );
    var adminTags = http.exchange(
      "/api/admin/documents/tags",
      HttpMethod.GET,
      new HttpEntity<>(headers(admin)),
      String[].class
    );
    assertEquals(200, adminTags.getStatusCode().value());
    String unique = "private-" + UUID.randomUUID().toString().substring(0, 8);
    documents.edit(
      owner,
      own.document().id(),
      new Edit("私有文档", "", null, "", List.of(unique), 1),
      "test"
    );
    adminTags = http.exchange(
      "/api/admin/documents/tags",
      HttpMethod.GET,
      new HttpEntity<>(headers(admin)),
      String[].class
    );
    assertFalse(Arrays.asList(adminTags.getBody()).contains(unique));
    assertEquals(
      400,
      http
        .exchange(
          "/api/documents/tags?scope=unknown",
          HttpMethod.GET,
          new HttpEntity<>(headers(owner)),
          String.class
        )
        .getStatusCode()
        .value()
    );
  }
}
