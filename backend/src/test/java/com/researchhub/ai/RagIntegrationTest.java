package com.researchhub.ai;

import static com.researchhub.aitask.Tasks.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.researchhub.aitask.*;
import com.researchhub.auth.*;
import com.researchhub.common.ApiException;
import com.researchhub.document.*;
import com.researchhub.user.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.*;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mock.web.*;
import org.springframework.test.context.*;
import org.springframework.test.context.bean.override.mockito.*;

@SpringBootTest(
  webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
  properties = {
    "app.ai-maintenance-enabled=false",
    "management.health.mail.enabled=false",
    "app.ai-worker-token=m4-worker-fixture-token-at-least-32-characters",
    "app.model-master-key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
  }
)
class RagIntegrationTest {

  static final String PREFIX = "researchhub:test:m4:" + UUID.randomUUID() + ":";
  static final Path STORAGE;

  static {
    try {
      STORAGE = Files.createTempDirectory("rh-m4-junit-");
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  @DynamicPropertySource
  static void properties(DynamicPropertyRegistry p) {
    p.add("app.redis-prefix", () -> PREFIX);
    p.add("app.storage-root", () -> STORAGE.toString());
  }

  @Autowired
  JdbcTemplate jdbc;

  @Autowired
  UserMapper users;

  @Autowired
  Passwords passwords;

  @Autowired
  AuthService auth;

  @Autowired
  DocumentService documents;

  @Autowired
  TaskService tasks;

  @Autowired
  TaskRepository repository;

  @Autowired
  TaskRuntime runtime;

  @Autowired
  TaskDiagnostics diagnostics;

  @Autowired
  RagService rag;

  @Autowired
  AiWorkGateway gateway;

  @Autowired
  SecretCipher cipher;

  @Autowired
  TestRestTemplate http;

  @MockitoSpyBean
  ModelService models;

  @MockitoBean
  JavaMailSender mail;

  User owner, other, admin;
  final List<Long> userIds = new ArrayList<>(),
    docIds = new ArrayList<>();
  final List<String> profiles = new ArrayList<>();

  @BeforeEach
  void setup() {
    String hash = passwords.encode("m4-fixture-secret");
    owner = user(0, hash);
    other = user(0, hash);
    admin = user(1, hash);
    doReturn(null).when(models).active("CHAT", false);
  }

  User user(int role, String hash) {
    User u = new User();
    u.email = "m4-it-" + UUID.randomUUID() + "@example.org";
    u.nickname = "测试研究者";
    u.role = role;
    u.status = 1;
    u.authVersion = 0L;
    u.passwordHash = hash;
    users.insert(u);
    userIds.add(u.id);
    return u;
  }

  long upload(User user, String visibility, String title) {
    var d = documents.upload(
      user,
      visibility,
      new Documents.Edit(title, "", 2026, "", List.of(), 1),
      new MockMultipartFile(
        "file",
        title + ".md",
        "text/markdown",
        (
          "# " +
          title +
          "\n\n合成研究材料，实验指标为 87.3，样本数 1200。\n" +
          UUID.randomUUID()
        ).getBytes(StandardCharsets.UTF_8)
      ),
      "m4-test"
    );
    docIds.add(d.document().id());
    return d.document().id();
  }

  Claim claim(String id) {
    Task t = repository.find(id, false);
    return tasks.claim(id, new ClaimBody("m4-worker", t.attempt(), t.dispatchVersion()));
  }

  String index(User user, long doc) {
    String id = rag.index(user, doc, UUID.randomUUID().toString(), false, "m4-test").task().id();
    Claim c = claim(id);
    assertTrue(c.claimed());
    Map<String, Object> chunk = new LinkedHashMap<>();
    chunk.put("id", UUID.randomUUID().toString());
    chunk.put("text", "合成材料的准确率为 87.3，样本数为 1200。");
    chunk.put("page", 2);
    chunk.put("section", "实验");
    chunk.put("anchor", "实验");
    String parent = UUID.randomUUID().toString();
    chunk.put("parentId", parent);
    var section = new LinkedHashMap<>(chunk);
    section.put("id", parent);
    tasks.finish(
      id,
      new FinishBody(
        "m4-worker",
        c.runVersion(),
        c.leaseToken(),
        "SUCCEEDED",
        "索引完成",
        false,
        Map.of("chunks", List.of(chunk), "sections", List.of(section), "markdownVersion", 3)
      )
    );
    return id;
  }

  String ask(long doc) {
    String conversation = rag.createConversation(owner);
    return rag
      .ask(
        owner,
        UUID.randomUUID().toString(),
        new RagService.Ask("准确率是多少？", List.of(doc), conversation, false, true),
        "m4-test"
      )
      .task()
      .id();
  }

  List<Map<String, Object>> evidence(String task, String chunk) {
    return runtime.locked(() -> gateway.evidence(repository.find(task, true), List.of(chunk)));
  }

  HttpHeaders headers(User user) {
    var response = new MockHttpServletResponse();
    auth.loginPassword(
      user.email,
      "m4-fixture-secret",
      "m4-it-" + UUID.randomUUID(),
      false,
      response
    );
    var h = new HttpHeaders();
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

  @AfterEach
  void cleanup() throws Exception {
    for (long uid : userIds) {
      jdbc.update(
        "DELETE FROM audit_log WHERE task_id IN (SELECT id FROM ai_task WHERE user_id=?)",
        uid
      );
      jdbc.update("DELETE FROM quota_ledger WHERE user_id=?", uid);
      jdbc.update("DELETE FROM ai_task WHERE user_id=?", uid);
      jdbc.update("DELETE FROM ai_quota_day WHERE user_id=?", uid);
      jdbc.update("DELETE FROM ai_conversation WHERE owner_id=?", uid);
    }
    for (long doc : docIds) {
      jdbc.update(
        "DELETE FROM ai_task_citation WHERE chunk_id IN (SELECT id FROM document_chunk WHERE document_id=?)",
        doc
      );
      jdbc.update("DELETE FROM document_chunk WHERE document_id=?", doc);
      jdbc.update("DELETE FROM vector_cleanup WHERE document_id=?", doc);
      jdbc.update("DELETE FROM document_cache_eviction WHERE document_id=?", doc);
      jdbc.update("DELETE FROM document_favorite WHERE document_id=?", doc);
      jdbc.update("DELETE FROM document_version WHERE document_id=?", doc);
      jdbc.update("DELETE FROM document WHERE id=?", doc);
      jdbc.update("DELETE FROM audit_log WHERE document_id=?", doc);
    }
    for (String id : profiles) jdbc.update("DELETE FROM ai_model_profile WHERE id=?", id);
    for (long uid : userIds) {
      jdbc.update("DELETE FROM audit_log WHERE actor_id=? OR target_user_id=?", uid, uid);
      users.deleteById(uid);
    }
    jdbc.update("DELETE FROM ai_runtime WHERE namespace=?", PREFIX);
    try (
      var cursor = redis.scan(
        ScanOptions.scanOptions()
          .match(PREFIX + "*")
          .count(200)
          .build()
      )
    ) {
      List<String> keys = new ArrayList<>();
      cursor.forEachRemaining(keys::add);
      if (!keys.isEmpty()) redis.delete(keys);
    }
    try (var stream = Files.list(STORAGE)) {
      for (Path file : stream.toList()) {
        jdbc.update(
          "DELETE FROM document_file_cleanup WHERE object_key=?",
          file.getFileName().toString()
        );
        Files.deleteIfExists(file);
      }
    }
  }

  @Autowired
  StringRedisTemplate redis;

  @Test
  void credentialsEncryptedMaskedAndRoleProtected() {
    String secret = "sk-fixture-private-secret-never-return";
    String id = models.save(
      admin,
      null,
      new ModelService.Edit(
        "测试连接",
        "CHAT",
        "DEEPSEEK",
        "https://api.deepseek.com",
        "deepseek-flash",
        secret,
        512,
        null
      ),
      "test"
    );
    profiles.add(id);
    assertFalse(
      jdbc
        .queryForObject("SELECT secret_cipher FROM ai_model_profile WHERE id=?", String.class, id)
        .contains(secret)
    );
    assertEquals(secret, models.configuration(id, true).get("apiKey"));
    String response = http
      .exchange("/api/admin/models", HttpMethod.GET, new HttpEntity<>(headers(admin)), String.class)
      .getBody();
    assertFalse(response.contains(secret));
    assertFalse(response.contains("secret_cipher"));
    assertTrue(response.contains("••••turn"));
    assertEquals(
      403,
      http
        .exchange(
          "/api/admin/models",
          HttpMethod.GET,
          new HttpEntity<>(headers(owner)),
          String.class
        )
        .getStatusCode()
        .value()
    );
    String encrypted = cipher.encrypt(secret, id);
    assertThrows(ApiException.class, () -> cipher.decrypt(encrypted, UUID.randomUUID().toString()));
  }

  @Test
  void keyBlankPreservesKeyAndRevisionRejectsLostUpdate() {
    String id = models.save(
      admin,
      null,
      new ModelService.Edit(
        "初始",
        "CHAT",
        "DEEPSEEK",
        "https://api.deepseek.com",
        "deepseek-flash",
        "sk-fixture-private-encrypted",
        512,
        null
      ),
      "test"
    );
    profiles.add(id);
    models.save(
      admin,
      id,
      new ModelService.Edit(
        "修改名称",
        "CHAT",
        "DEEPSEEK",
        "https://api.deepseek.com",
        "deepseek-flash",
        "",
        768,
        1L
      ),
      "test"
    );
    assertEquals("sk-fixture-private-encrypted", models.configuration(id, true).get("apiKey"));
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        models.save(
          admin,
          id,
          new ModelService.Edit(
            "旧修改",
            "CHAT",
            "DEEPSEEK",
            "https://api.deepseek.com",
            "deepseek-flash",
            "",
            512,
            1L
          ),
          "test"
        )
      ).status
    );
  }

  @Test
  void rejectsPrivateEndpointsAndUnsupportedCapabilities() {
    for (String url : List.of(
      "http://127.0.0.1:18080",
      "https://127.0.0.1",
      "https://169.254.169.254",
      "https://100.64.0.1",
      "https://[fc00::1]",
      "https://[2001:db8::1]",
      "https://198.18.0.1",
      "https://user:pass@api.deepseek.com",
      "https://api.deepseek.com?secret=x"
    ))
      assertThrows(ApiException.class, () -> models.normalizeUrl("DEEPSEEK", url));
    assertThrows(ApiException.class, () ->
      models.save(
        admin,
        null,
        new ModelService.Edit(
          "用途错误",
          "EMBEDDING",
          "DEEPSEEK",
          "https://api.deepseek.com",
          "deepseek-flash",
          "sk-fixture-test",
          512,
          null
        ),
        "test"
      )
    );
  }

  @Test
  void indexCommitStoresOnlyCurrentVersionAndChatUsesSeparateQuota() {
    long doc = upload(owner, "PRIVATE", "指标文档");
    index(owner, doc);
    assertEquals("READY", documents.detail(owner, doc).document().indexStatus());
    String id = ask(doc);
    assertEquals("RAG_ANSWER", repository.find(id, false).taskType());
    assertEquals(0, tasks.quota(owner).used());
    assertEquals(1, repository.used(owner.id, runtime.day(), "CHAT_TURN"));
    assertTrue(tasks.detail(owner, id).mock());
  }

  @Test
  void indexIsAdmittedAtZeroQuotaButStillUsesIdempotencyAndExecutionSlots() {
    tasks.editQuota(admin, owner.id, new QuotaBody(0, 1), "index-exemption");
    long firstDoc = upload(owner, "PRIVATE", "索引额度验收一");
    long secondDoc = upload(owner, "PRIVATE", "索引额度验收二");
    String key = "index-exemption-fixed-key";
    var first = rag.index(owner, firstDoc, key, false, "test").task();
    assertTrue(first.admitted());
    assertEquals("QUEUED", first.status());
    assertEquals(first.id(), rag.index(owner, firstDoc, key, false, "test").task().id());
    assertEquals(
      "INDEX_IN_PROGRESS",
      assertThrows(ApiException.class, () ->
        rag.index(owner, firstDoc, "index-exemption-other-key", false, "test")
      ).code
    );
    var second = rag.index(owner, secondDoc, "index-exempt-second", false, "test").task();
    assertTrue(second.admitted());
    assertTrue(claim(first.id()).claimed());
    // 即使没有每日次数限制，第二项索引仍然受到每用户一个运行槽位的约束。
    assertFalse(claim(second.id()).claimed());
    assertEquals("RETRY_WAIT", repository.find(second.id(), false).status());
    assertEquals("SLOT_WAIT", repository.find(second.id(), false).errorCode());
    assertEquals(0, tasks.quota(owner).used());
    assertEquals(0, tasks.quota(owner).reserved());
    assertEquals(0, tasks.quota(owner).remaining());
    assertEquals(
      0,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM quota_ledger WHERE user_id=?",
        Integer.class,
        owner.id
      )
    );
    assertNull(redis.opsForValue().get(runtime.reservation(first.id())));

    tasks.cancel(owner, second.id(), "test");
    assertEquals("CANCELLED", repository.find(second.id(), false).status());
    assertEquals(0, tasks.quota(owner).used());
  }

  @Test
  void legacyIndexDebitsAndPendingReservationsAreExcludedWhileOtherQuotasStillApply() {
    tasks.editQuota(admin, owner.id, new QuotaBody(1, 2), "index-exemption");
    long doc = upload(owner, "PRIVATE", "旧索引流水");
    String indexed = index(owner, doc);
    // 模拟升级前的索引扣次流水；保留历史记录，但当前额度不能再扣这次。
    repository.debit(indexed, owner.id, runtime.day());
    long secondDoc = upload(owner, "PRIVATE", "待恢复的索引");
    String pending = rag.index(owner, secondDoc, "index-legacy-pending", false, "test").task().id();
    // 模拟旧版本在 Redis 预扣后、确认事务提交前中断的状态。
    jdbc.update(
      "UPDATE ai_task SET admitted=FALSE,status='CREATED',step='CONFIRMING' WHERE id=?",
      pending
    );
    redis.opsForValue().set(runtime.reservation(pending), pending, java.time.Duration.ofMinutes(5));
    assertEquals(0, tasks.quota(owner).used());
    assertEquals(0, tasks.quota(owner).reserved());
    assertEquals(1, tasks.quota(owner).remaining());
    tasks.maintain();
    assertTrue(repository.find(pending, false).admitted());
    assertEquals("QUEUED", repository.find(pending, false).status());
    assertEquals(1, tasks.quota(owner).remaining());
    assertEquals(
      1,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM quota_ledger WHERE user_id=?",
        Integer.class,
        owner.id
      )
    );

    var simulated = new Input("模拟额度验收", "检查计次规则", "SUCCESS", 1);
    assertTrue(
      tasks.submit(owner, "index-exemption-mock-one", simulated, "test").task().admitted()
    );
    assertEquals(1, tasks.quota(owner).used());
    assertEquals(0, tasks.quota(owner).remaining());
    assertEquals(
      429,
      assertThrows(ApiException.class, () ->
        tasks.submit(owner, "index-exemption-mock-two", simulated, "test")
      ).status
    );
    String answer = ask(doc);
    assertEquals("RAG_ANSWER", repository.find(answer, false).taskType());
    assertEquals(1, repository.used(owner.id, runtime.day(), "CHAT_TURN"));
    assertEquals(1, tasks.quota(owner).used());
    // 管理员列表与成员自己的额度必须保持一致，历史索引 DEBIT 仍留在 SQL。
    var rows = (List<?>) diagnostics.users(owner.email, 1, 10).get("items");
    assertEquals(1, ((Map<?, ?>) rows.get(0)).get("used"));
    assertEquals(
      1,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM quota_ledger WHERE task_id=?",
        Integer.class,
        indexed
      )
    );
  }

  @Test
  void privateRetrievalDeniedIncludingAdministratorAndConversationOwner() {
    long doc = upload(owner, "PRIVATE", "私有文档");
    index(owner, doc);
    for (User visitor : List.of(other, admin)) {
      assertEquals(
        404,
        assertThrows(ApiException.class, () ->
          rag.index(visitor, doc, "foreign-index-key", false, "test")
        ).status
      );
      String conversation = rag.createConversation(visitor);
      assertEquals(
        404,
        assertThrows(ApiException.class, () ->
          rag.ask(
            visitor,
            "foreign-ask-key",
            new RagService.Ask("问题", List.of(doc), conversation, false, true),
            "test"
          )
        ).status
      );
    }
    String conversation = rag.createConversation(owner);
    assertEquals(
      404,
      assertThrows(ApiException.class, () -> rag.conversationDetail(admin, conversation)).status
    );
  }

  @Test
  void candidateIdsAreRevalidatedAndUnknownCitationIsRemoved() {
    long own = upload(owner, "PRIVATE", "本人文档"),
      foreign = upload(other, "PRIVATE", "他人文档");
    index(owner, own);
    index(other, foreign);
    String id = ask(own);
    Claim c = claim(id);
    String ownChunk = jdbc.queryForObject(
        "SELECT id FROM document_chunk WHERE document_id=?",
        String.class,
        own
      ),
      foreignChunk = jdbc.queryForObject(
        "SELECT id FROM document_chunk WHERE document_id=?",
        String.class,
        foreign
      );
    assertTrue(evidence(id, foreignChunk).isEmpty());
    assertEquals(1, evidence(id, ownChunk).size());
    tasks.finish(
      id,
      new FinishBody(
        "m4-worker",
        c.runVersion(),
        c.leaseToken(),
        "SUCCEEDED",
        "准确率为 87.3 [C1]，另一来源 [C99]",
        false,
        Map.of()
      )
    );
    var detail = tasks.detail(owner, id);
    assertEquals(1, detail.citations().size());
    assertTrue(detail.result().contains("[C1]"));
    assertFalse(detail.result().contains("[C99]"));
  }

  @Test
  void documentWithdrawalBlocksPriorAnswerAndStream() {
    long doc = upload(admin, "PUBLIC", "公开指标");
    index(admin, doc);
    String id = ask(doc);
    Claim c = claim(id);
    String chunk = jdbc.queryForObject(
      "SELECT id FROM document_chunk WHERE document_id=?",
      String.class,
      doc
    );
    evidence(id, chunk);
    tasks.finish(
      id,
      new FinishBody(
        "m4-worker",
        c.runVersion(),
        c.leaseToken(),
        "SUCCEEDED",
        "准确率 87.3 [C1]",
        false,
        Map.of()
      )
    );
    // 仅调整成员可见范围：历史回答和证据随授权一起撤销，索引仍然有效。
    documents.editAudience(
      admin,
      doc,
      new Documents.Audience("SELECTED", List.of(other.id), 1),
      "scope"
    );
    assertEquals(410, assertThrows(ApiException.class, () -> tasks.detail(owner, id)).status);
    assertEquals("READY", documents.detail(other, doc).document().indexStatus());
    assertEquals(1, documents.detail(other, doc).document().revision());
    documents.editAudience(admin, doc, new Documents.Audience("ALL", List.of(), 2), "scope");
    assertEquals(1, tasks.detail(owner, id).citations().size());
    documents.published(admin, doc, new Documents.Status(false, 1), "withdraw");
    assertEquals(410, assertThrows(ApiException.class, () -> tasks.detail(owner, id)).status);
    assertEquals(
      410,
      http
        .exchange(
          "/api/ai/tasks/" + id + "/events",
          HttpMethod.GET,
          new HttpEntity<>(headers(owner)),
          String.class
        )
        .getStatusCode()
        .value()
    );
    assertTrue(
      rag
        .documents(owner, "public")
        .stream()
        .noneMatch(d -> ((Number) d.get("id")).longValue() == doc)
    );
  }

  @Test
  void editInvalidatesIndexAndLateWorkerCannotPublishAnswer() {
    long doc = upload(owner, "PRIVATE", "版本文档");
    index(owner, doc);
    String id = ask(doc);
    Claim c = claim(id);
    documents.edit(owner, doc, new Documents.Edit("改名", "", 2026, "", List.of(), 1), "edit");
    assertEquals("STALE", documents.detail(owner, doc).document().indexStatus());
    tasks.finish(
      id,
      new FinishBody(
        "m4-worker",
        c.runVersion(),
        c.leaseToken(),
        "SUCCEEDED",
        "迟到的私人结果",
        false,
        Map.of()
      )
    );
    assertEquals("CANCELLED", repository.find(id, false).status());
    assertNull(repository.find(id, false).result());
  }

  @Test
  void consentRequiredForRealModelAndMultiDocumentAnalysisIsDurable() {
    long doc = upload(owner, "PRIVATE", "甲研究"),
      second = upload(owner, "PRIVATE", "乙研究");
    index(owner, doc);
    index(owner, second);
    String conversation = rag.createConversation(owner);
    doReturn(
      Map.of(
        "id",
        "model-fixture",
        "model",
        "fixture-model",
        "provider",
        "DEEPSEEK",
        "name",
        "fixture",
        "revision",
        1L
      )
    )
      .when(models)
      .active("CHAT", false);
    assertEquals(
      "EXTERNAL_CONSENT_REQUIRED",
      assertThrows(ApiException.class, () ->
        rag.ask(
          owner,
          "consent-test-key",
          new RagService.Ask("问题", List.of(doc), conversation, false, false),
          "test"
        )
      ).code
    );
    var task = rag.analyze(
      owner,
      "analysis-test-key",
      new RagService.Analyze("比较方法", List.of(doc, second), false, true),
      "test"
    );
    assertEquals("DOCUMENT_ANALYSIS", repository.find(task.task().id(), false).taskType());
    assertEquals(1, tasks.quota(owner).used());
  }

  @Test
  void duplicateTurnIsOneTaskAndDeletingConversationRevokesAnswer() {
    long doc = upload(owner, "PRIVATE", "对话资料");
    index(owner, doc);
    String cid = rag.createConversation(owner);
    var request = new RagService.Ask("比较指标", List.of(doc), cid, false, true);
    var a = rag.ask(owner, "same-turn-request", request, "test");
    var b = rag.ask(owner, "same-turn-request", request, "test");
    assertEquals(a.task().id(), b.task().id());
    assertEquals(1, repository.used(owner.id, runtime.day(), "CHAT_TURN"));
    assertEquals(
      409,
      assertThrows(ApiException.class, () ->
        rag.ask(owner, "another-turn-request", request, "test")
      ).status
    );
    rag.deleteConversation(owner, cid);
    assertEquals(
      404,
      assertThrows(ApiException.class, () -> rag.conversationDetail(owner, cid)).status
    );
    assertEquals("CANCELLED", repository.find(a.task().id(), false).status());
    assertEquals(
      410,
      assertThrows(ApiException.class, () -> tasks.detail(owner, a.task().id())).status
    );
  }

  @Test
  void modelCallBudgetIsSeparateAndReservedOnlyOncePerAttempt() {
    long doc = upload(owner, "PRIVATE", "预算材料");
    index(owner, doc);
    String profile = models.save(
      admin,
      null,
      new ModelService.Edit(
        "预算测试",
        "CHAT",
        "DEEPSEEK",
        "https://api.deepseek.com",
        "deepseek-flash",
        "sk-fixture-budget-encrypted",
        131072,
        null
      ),
      "test"
    );
    profiles.add(profile);
    doReturn(models.configuration(profile, false)).when(models).active("CHAT", false);
    String cid = rag.createConversation(owner);
    String first = rag
      .ask(
        owner,
        "budget-first-turn",
        new RagService.Ask("指标？", List.of(doc), cid, true, false),
        "test"
      )
      .task()
      .id();
    claim(first);
    runtime.locked(() -> {
      gateway.reserveModel(repository.find(first, true));
      gateway.reserveModel(repository.find(first, true));
      return null;
    });
    assertEquals(
      1,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM ai_model_usage WHERE task_id=?",
        Integer.class,
        first
      )
    );
    assertEquals(
      196608 + 8192 + 131072,
      jdbc.queryForObject(
        "SELECT reserved_tokens FROM ai_model_usage WHERE task_id=?",
        Integer.class,
        first
      )
    );
    jdbc.update("UPDATE ai_model_usage SET reserved_tokens=500000 WHERE task_id=?", first);
    String otherCid = rag.createConversation(owner);
    String second = rag
      .ask(
        owner,
        "budget-second-turn",
        new RagService.Ask("样本数？", List.of(doc), otherCid, true, false),
        "test"
      )
      .task()
      .id();
    claim(second);
    assertEquals(
      "MODEL_TOKEN_BUDGET",
      assertThrows(ApiException.class, () ->
        runtime.locked(() -> {
          gateway.reserveModel(repository.find(second, true));
          return null;
        })
      ).code
    );
    assertEquals(0, tasks.quota(owner).used());
  }

  @Test
  void changingProviderCannotSilentlyReuseAnotherProviderKey() {
    String id = models.save(
      admin,
      null,
      new ModelService.Edit(
        "原厂商",
        "CHAT",
        "DEEPSEEK",
        "https://api.deepseek.com",
        "deepseek-flash",
        "sk-fixture-provider-secret",
        512,
        null
      ),
      "test"
    );
    profiles.add(id);
    assertEquals(
      "MODEL_KEY_REQUIRED",
      assertThrows(ApiException.class, () ->
        models.save(
          admin,
          id,
          new ModelService.Edit(
            "新厂商",
            "CHAT",
            "OPENAI_COMPATIBLE",
            "https://api.deepseek.com",
            "fixture-model",
            "",
            512,
            1L
          ),
          "test"
        )
      ).code
    );
  }

  @Test
  void modelApiAcceptsLargeOutputLimitsAndStillRejectsNonPositiveValues() {
    HttpHeaders h = headers(admin);
    var response = http.exchange(
      "/api/admin/models",
      HttpMethod.POST,
      new HttpEntity<>(
        new ModelService.Edit(
          "大输出配置",
          "CHAT",
          "DEEPSEEK",
          "https://api.deepseek.com",
          "deepseek-flash",
          "sk-fixture-large-output",
          131072,
          null
        ),
        h
      ),
      Map.class
    );
    assertEquals(200, response.getStatusCode().value());
    String id = (String) response.getBody().get("id");
    profiles.add(id);
    assertEquals(131072, models.configuration(id, false).get("maxTokens"));
    for (int invalid : List.of(0, -1))
      assertEquals(
        400,
        http
          .exchange(
            "/api/admin/models/" + id,
            HttpMethod.PUT,
            new HttpEntity<>(
              new ModelService.Edit(
                "大输出配置",
                "CHAT",
                "DEEPSEEK",
                "https://api.deepseek.com",
                "deepseek-flash",
                "",
                invalid,
                1L
              ),
              h
            ),
            Map.class
          )
          .getStatusCode()
          .value()
      );
    assertEquals(
      200,
      http
        .exchange(
          "/api/admin/models/" + id,
          HttpMethod.PUT,
          new HttpEntity<>(
            new ModelService.Edit(
              "大输出配置",
              "CHAT",
              "DEEPSEEK",
              "https://api.deepseek.com",
              "deepseek-flash",
              "",
              1,
              1L
            ),
            h
          ),
          Map.class
        )
        .getStatusCode()
        .value()
    );
    assertEquals(1, models.configuration(id, false).get("maxTokens"));
    assertEquals("sk-fixture-large-output", models.configuration(id, true).get("apiKey"));
  }

  @Test
  void longRagProgressAndResultAreStoredThroughWorkerHttpCallbacks() {
    long doc = upload(owner, "PRIVATE", "长回答材料");
    index(owner, doc);
    String id = ask(doc);
    Claim c = claim(id);
    String chunk = jdbc.queryForObject(
      "SELECT id FROM document_chunk WHERE document_id=?",
      String.class,
      doc
    );
    evidence(id, chunk);
    String expected = "详细研究结论与原文分析。".repeat(3000) + " [C1]";
    for (int start = 0, seq = 1; start < expected.length(); start += 900, seq++) tasks.progress(
      id,
      new ProgressBody(
        "m4-worker",
        c.runVersion(),
        c.leaseToken(),
        seq,
        50,
        "SIMULATING",
        expected.substring(start, Math.min(start + 900, expected.length()))
      )
    );
    assertEquals(expected, tasks.detail(owner, id).output());
    HttpHeaders h = new HttpHeaders();
    h.setContentType(MediaType.APPLICATION_JSON);
    h.set("X-Worker-Token", "m4-worker-fixture-token-at-least-32-characters");
    assertEquals(
      200,
      http
        .exchange(
          "/internal/ai/tasks/" + id + "/finish",
          HttpMethod.POST,
          new HttpEntity<>(
            new FinishBody(
              "m4-worker",
              c.runVersion(),
              c.leaseToken(),
              "SUCCEEDED",
              expected,
              false,
              Map.of()
            ),
            h
          ),
          Map.class
        )
        .getStatusCode()
        .value()
    );
    assertEquals(expected, tasks.detail(owner, id).result());
    assertEquals(expected, tasks.detail(owner, id).output());
  }

  @Test
  void indexLimitFailureKeepsSpecificReasonWithoutAutomaticRetry() {
    long doc = upload(owner, "PRIVATE", "索引限制材料");
    String id = rag.index(owner, doc, UUID.randomUUID().toString(), false, "m4-test").task().id();
    Claim c = claim(id);
    tasks.finish(
      id,
      new FinishBody(
        "m4-worker",
        c.runVersion(),
        c.leaseToken(),
        "FAILED",
        null,
        false,
        Map.of("errorCode", "DOCUMENT_CHUNK_LIMIT")
      )
    );
    assertEquals("FAILED", repository.find(id, false).status());
    assertEquals("DOCUMENT_CHUNK_LIMIT", tasks.detail(owner, id).task().errorCode());
    assertEquals(1, repository.find(id, false).attempt());
  }

  @Test
  void indexRetryUsesNewGenerationWithoutConsumingDailyQuota() {
    long doc = upload(owner, "PRIVATE", "重试材料");
    String id = rag.index(owner, doc, UUID.randomUUID().toString(), false, "m4-test").task().id();
    Claim first = claim(id);
    String oldGeneration = (String) AiWorkGateway.map(first.work().get("document")).get(
      "generation"
    );
    tasks.finish(
      id,
      new FinishBody(
        "m4-worker",
        first.runVersion(),
        first.leaseToken(),
        "FAILED",
        null,
        false,
        Map.of("errorCode", "PDF_PARSE_FAILED")
      )
    );
    tasks.retry(
      owner,
      id,
      new RetryBody(repository.find(id, false).runVersion()),
      "index-retry-test"
    );
    jdbc.update(
      "UPDATE ai_task SET next_retry_at=DATE_SUB(UTC_TIMESTAMP(6),INTERVAL 1 SECOND) WHERE id=?",
      id
    );
    tasks.maintain();
    Claim second = claim(id);
    String newGeneration = (String) AiWorkGateway.map(second.work().get("document")).get(
      "generation"
    );
    assertNotEquals(oldGeneration, newGeneration);
    assertEquals(
      newGeneration,
      jdbc.queryForObject(
        "SELECT generation FROM document_index WHERE document_id=?",
        String.class,
        doc
      )
    );
    assertTrue(
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM vector_cleanup WHERE document_id=? AND generation=?",
        Integer.class,
        doc,
        oldGeneration
      ) > 0
    );
    assertEquals(
      0,
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM vector_cleanup WHERE document_id=? AND generation=?",
        Integer.class,
        doc,
        newGeneration
      )
    );
    assertEquals(0, tasks.quota(owner).used());
  }

  @Test
  void evidenceExpandsCompleteParentDeduplicatesAndUsesParentPage() {
    long doc = upload(owner, "PRIVATE", "完整证据");
    index(owner, doc);
    String id = ask(doc);
    claim(id);
    var row = jdbc.queryForMap("SELECT * FROM document_chunk WHERE document_id=?", doc);
    String chunk = (String) row.get("id"),
      parent = (String) row.get("parent_id");
    String full = "完整背景。".repeat(300) + "表格末尾的准确率为 87.3。";
    jdbc.update("UPDATE document_section SET content=?,page=7 WHERE id=?", full, parent);
    String second = UUID.randomUUID().toString();
    jdbc.update(
      "INSERT INTO document_chunk(id,document_id,revision,generation,ordinal,page,section,anchor,content,parent_id) VALUES(?,?,?,?,?,?,?,?,?,?)",
      second,
      doc,
      1,
      row.get("generation"),
      1,
      2,
      "实验",
      "实验",
      "另一个检索命中",
      parent
    );
    var result = runtime.locked(() ->
      gateway.evidence(repository.find(id, true), List.of(chunk, second))
    );
    assertEquals(1, result.size());
    assertEquals(full, result.get(0).get("quote"));
    assertEquals(7, ((Number) result.get(0).get("page")).intValue());
  }

  @Test
  void oldPipelineNeedsReindexAndSystemReplyDoesNotReserveModelUsage() {
    long doc = upload(owner, "PRIVATE", "旧版索引");
    index(owner, doc);
    jdbc.update(
      "UPDATE document_index SET embedding_json=JSON_REMOVE(embedding_json,'$.pipelineVersion') WHERE document_id=?",
      doc
    );
    assertEquals("STALE", documents.detail(owner, doc).document().indexStatus());
    index(owner, doc);
    String id = ask(doc);
    Claim c = claim(id);
    tasks.finish(
      id,
      new FinishBody(
        "m4-worker",
        c.runVersion(),
        c.leaseToken(),
        "SUCCEEDED",
        "你好，当前选择了论文资料。",
        false,
        Map.of("systemReply", true, "providedCodes", List.of())
      )
    );
    assertEquals("SYSTEM", tasks.detail(owner, id).modelInfo().get("mode"));
    assertEquals(
      0,
      jdbc.queryForObject("SELECT COUNT(*) FROM ai_model_usage WHERE task_id=?", Integer.class, id)
    );
  }

  @Test
  void markdownParentReturnsBodyButCitationKeepsMatchedHeadingAnchor() {
    long doc = upload(owner, "PRIVATE", "有正文的面试笔记");
    index(owner, doc);
    String id = ask(doc);
    claim(id);
    var row = jdbc.queryForMap("SELECT id,parent_id FROM document_chunk WHERE document_id=?", doc);
    String chunk = (String) row.get("id"),
      parent = (String) row.get("parent_id");
    jdbc.update(
      "UPDATE document_section SET page=NULL,anchor='面试问题整理',heading='面试问题整理',content='### 公司甲\\n#### Vue 通信\\n父组件 props，子组件 emit' WHERE id=?",
      parent
    );
    jdbc.update(
      "UPDATE document_chunk SET page=NULL,anchor='vue-通信',section='Vue 通信' WHERE id=?",
      chunk
    );
    var quote = evidence(id, chunk).get(0);
    assertEquals("vue-通信", quote.get("anchor"));
    assertEquals("Vue 通信", quote.get("section"));
    assertTrue(quote.get("quote").toString().contains("子组件 emit"));
    jdbc.update(
      "UPDATE document_index SET embedding_json=JSON_REMOVE(embedding_json,'$.markdownVersion') WHERE document_id=?",
      doc
    );
    assertEquals("STALE", documents.detail(owner, doc).document().indexStatus());
  }

  @Test
  void oldMarkdownParserCannotPublishAFreshIndex() {
    long doc = upload(owner, "PRIVATE", "旧解析器结果");
    String id = rag
      .index(owner, doc, UUID.randomUUID().toString(), false, "test-old-parser")
      .task()
      .id();
    Claim c = claim(id);
    var chunk = Map.<String, Object>of(
      "id",
      UUID.randomUUID().toString(),
      "text",
      "只有旧版分块格式，没有新版解析版本"
    );
    var error = assertThrows(ApiException.class, () ->
      tasks.finish(
        id,
        new FinishBody(
          "m4-worker",
          c.runVersion(),
          c.leaseToken(),
          "SUCCEEDED",
          "旧版解析完成",
          false,
          Map.of("chunks", List.of(chunk))
        )
      )
    );
    assertEquals("BAD_INDEX_RESULT", error.code);
    assertNotEquals(
      "READY",
      jdbc.queryForObject("SELECT state FROM document_index WHERE document_id=?", String.class, doc)
    );
  }

  @Test
  void modelBudgetReservesBoundSourceInsteadOfMaximumContextForASmallDocument() {
    long doc = upload(owner, "PRIVATE", "短资料预算");
    index(owner, doc);
    String profile = models.save(
      admin,
      null,
      new ModelService.Edit(
        "短资料测试",
        "CHAT",
        "DEEPSEEK",
        "https://api.deepseek.com",
        "deepseek-flash",
        "sk-fixture-context-budget",
        512,
        null
      ),
      "test"
    );
    profiles.add(profile);
    doReturn(models.configuration(profile, false)).when(models).active("CHAT", false);
    String cid = rag.createConversation(owner);
    String id = rag
      .ask(
        owner,
        UUID.randomUUID().toString(),
        new RagService.Ask("资料内容？", List.of(doc), cid, true, false),
        "test"
      )
      .task()
      .id();
    claim(id);
    String chunk = jdbc.queryForObject(
      "SELECT id FROM document_chunk WHERE document_id=?",
      String.class,
      doc
    );
    var quote = evidence(id, chunk).get(0).get("quote").toString();
    runtime.locked(() -> {
      gateway.reserveModel(repository.find(id, true));
      return null;
    });
    long reserved = jdbc.queryForObject(
      "SELECT reserved_tokens FROM ai_model_usage WHERE task_id=?",
      Long.class,
      id
    );
    assertTrue(reserved >= quote.getBytes(StandardCharsets.UTF_8).length + 8192 + 512);
    assertTrue(reserved < 196608 + 8192 + 512);
  }
}
