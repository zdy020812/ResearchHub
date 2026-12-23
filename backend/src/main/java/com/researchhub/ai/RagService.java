package com.researchhub.ai;

import static com.researchhub.ai.AiWorkGateway.*;
import static com.researchhub.aitask.Tasks.*;

import com.researchhub.aitask.*;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.document.DocumentRepository;
import com.researchhub.document.DocumentService;
import com.researchhub.user.User;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 资料问答业务编排。选择可读文档和有效索引，确认外部发送授权，建立会话并提交索引/问答/分析任务。向量检索和生成在 Python 服务执行，这里负责业务身份、任务意图及会话持久化。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class RagService {

  public record Ask(
    @NotBlank @Size(max = 4000) String question,
    @NotEmpty @Size(max = 10) List<@NotNull Long> documentIds,
    @NotBlank String conversationId,
    boolean externalConsent,
    boolean mock
  ) {}

  public record Analyze(
    @NotBlank @Size(max = 4000) String question,
    @NotEmpty @Size(max = 10) List<@NotNull Long> documentIds,
    boolean externalConsent,
    boolean mock
  ) {}

  private final JdbcTemplate jdbc;
  private final ModelService models;
  private final DocumentService documents;
  private final DocumentRepository documentRepository;
  private final TaskService tasks;
  private final TaskRepository repository;
  private final AiWorkGateway gateway;
  private final TaskSettings settings;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public RagService(
    JdbcTemplate jdbc,
    ModelService models,
    DocumentService documents,
    TaskService tasks,
    TaskRepository repository,
    AiWorkGateway gateway,
    TaskSettings settings,
    DocumentRepository documentRepository
  ) {
    this.jdbc = jdbc;
    this.models = models;
    this.documents = documents;
    this.tasks = tasks;
    this.repository = repository;
    this.gateway = gateway;
    this.settings = settings;
    this.documentRepository = documentRepository;
  }

  /**
   * 读取当前功能所需配置，内部连接参数与前端展示字段需区分。
   */
  public Map<String, Object> settings(User user) {
    var chat = models.active("CHAT", false);
    var embed = models.active("EMBEDDING", false);
    var result = new LinkedHashMap<String, Object>();
    result.put("mode", chat == null ? "MOCK" : "REAL");
    result.put("model", chat == null ? "本地模拟回答" : chat.get("model"));
    result.put("provider", chat == null ? "MOCK" : chat.get("provider"));
    result.put("profileName", chat == null ? "未启用外部模型" : chat.get("name"));
    result.put("embedding", embed == null ? "未启用 Embedding" : embed.get("name"));
    result.put("embeddingExternal", embed != null && !embed.get("provider").equals("LOCAL"));
    result.put("dailyChatLimit", settings.dailyChatLimit);
    result.put(
      "chatUsed",
      repository.used(
        user.id,
        java.time.LocalDate.ofInstant(repository.now(), settings.zone),
        "CHAT_TURN"
      )
    );
    return result;
  }

  /**
   * 取得当前任务或成员可访问的资料集合。
   */
  public List<Map<String, Object>> documents(User user, String scope) {
    if (!Set.of("private", "public").contains(scope)) throw new ApiException(
      400,
      "BAD_SCOPE",
      "文档范围无效"
    );
    String where = scope.equals("public")
      ? "d.visibility='PUBLIC' AND " + DocumentRepository.publicAudienceSql("?", "?")
      : "d.visibility='PRIVATE' AND d.owner_id=?";
    Object[] args = scope.equals("public")
      ? new Object[] { user.role, user.id }
      : new Object[] { user.id };
    return jdbc.query(
      "SELECT d.id,d.title,d.revision,d.visibility,v.format,i.state,i.chunk_count,i.task_id,i.revision index_revision,i.diagnostics_json,t.status task_status FROM document d JOIN document_version v ON v.document_id=d.id AND v.version=1 LEFT JOIN document_index i ON i.document_id=d.id LEFT JOIN ai_task t ON t.id=i.task_id WHERE d.status='ACTIVE' AND " +
        where +
        " ORDER BY d.id DESC LIMIT 200",
      (r, n) -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", r.getLong("id"));
        m.put("title", r.getString("title"));
        m.put("format", r.getString("format"));
        m.put("revision", r.getLong("revision"));
        m.put("visibility", r.getString("visibility"));
        String state = documentRepository.indexState(r.getLong("id"), r.getLong("revision"));
        if ("READY".equals(state) && r.getString("diagnostics_json") != null) try {
          m.put(
            "indexInfo",
            new com.fasterxml.jackson.databind.ObjectMapper().readValue(
              r.getString("diagnostics_json"),
              Map.class
            )
          );
        } catch (Exception ignored) {}
        m.put("indexStatus", state == null ? "NOT_INDEXED" : state);
        m.put("chunkCount", r.getInt("chunk_count"));
        m.put("taskId", r.getString("task_id"));
        m.put("canIndex", scope.equals("private") || user.role == 1);
        return m;
      },
      args
    );
  }

  /**
   * 提交文档索引任务，后续解析、分块和向量化由计算服务执行。
   */
  public Submitted index(User user, long id, String key, boolean consent, String request) {
    // 先按业务权限校验正文，再固定版本、向量配置和本轮 generation；异步 Worker 不能自行扩大范围。
    var view = documents.detail(user, id);
    var doc = view.document();
    if (!view.canEdit()) throw new ApiException(403, "INDEX_FORBIDDEN", "公共文档索引由管理员维护");
    var embedding = models.active("EMBEDDING", false);
    if (embedding == null) throw new ApiException(
      409,
      "EMBEDDING_NOT_CONFIGURED",
      "请管理员启用 Embedding 配置"
    );
    if (!embedding.get("provider").equals("LOCAL") && !consent) throw consent();
    String generation = UUID.nameUUIDFromBytes(
      (user.id + ":" + id + ":" + doc.revision() + ":" + key).getBytes(StandardCharsets.UTF_8)
    ).toString();
    Map<String, Object> d = Map.of(
      "id",
      id,
      "revision",
      doc.revision(),
      "generation",
      generation,
      "ownerId",
      doc.ownerId(),
      "visibility",
      doc.visibility(),
      "format",
      doc.format()
    );
    var w = new LinkedHashMap<String, Object>();
    w.put("document", d);
    w.put("embedding", embedding);
    w.put("mode", "LOCAL");
    w.put("request", Map.of("id", id, "revision", doc.revision()));
    return tasks.submitWork(
      user,
      key,
      new Input(
        "建立索引：" + shorten(doc.title(), 85),
        "为文档 " + id + " 的第 " + doc.revision() + " 版本建立索引",
        "SUCCESS",
        1
      ),
      request,
      "INDEX_DOCUMENT",
      w
    );
  }

  /**
   * 构造缺少外部资料发送授权时的业务错误。
   */
  private ApiException consent() {
    return new ApiException(
      400,
      "EXTERNAL_CONSENT_REQUIRED",
      "请确认允许将选中资料片段与问题发送至当前模型服务"
    );
  }

  /**
   * 在提交问答/分析前校验问题、所选文档、索引与外部发送授权。
   */
  public Map<String, Object> prepare(
    User user,
    String question,
    List<Long> ids,
    boolean consent,
    boolean mock
  ) {
    // 检索只能组合当前可读、索引已完成且向量空间相同的文档。授权发送外部模型由服务端再次确认。
    var selected = new ArrayList<Map<String, Object>>();
    Map<String, Object> embedding = null;
    for (long id : ids.stream().distinct().sorted().toList()) {
      var d = documents.detail(user, id).document();
      if (!documentRepository.indexState(id, d.revision()).equals("READY")) throw new ApiException(
        409,
        "DOCUMENT_NOT_INDEXED",
        "文档需要以当前 Embedding 配置重新索引"
      );
      var index = jdbc
        .queryForList(
          "SELECT * FROM document_index WHERE document_id=? AND revision=? AND state='READY'",
          id,
          d.revision()
        )
        .stream()
        .findFirst()
        .orElseThrow(() ->
          new ApiException(409, "DOCUMENT_NOT_INDEXED", "所选文档尚未完成当前版本的索引")
        );
      Map<String, Object> config;
      try {
        config = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
          index.get("embedding_json").toString(),
          new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {}
        );
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
      if (
        embedding != null && !embedding.get("fingerprint").equals(config.get("fingerprint"))
      ) throw new ApiException(
        409,
        "MIXED_EMBEDDINGS",
        "所选文档使用不同 Embedding，请以相同配置重新索引"
      );
      embedding = config;
      selected.add(
        Map.of(
          "id",
          id,
          "revision",
          d.revision(),
          "generation",
          index.get("generation"),
          "ownerId",
          d.ownerId(),
          "visibility",
          d.visibility(),
          "title",
          d.title(),
          "format",
          d.format()
        )
      );
    }
    var chat = mock ? null : models.active("CHAT", false);
    if (
      (chat != null || (embedding != null && !embedding.get("provider").equals("LOCAL"))) &&
      !consent
    ) throw consent();
    var w = new LinkedHashMap<String, Object>();
    w.put("question", question.trim());
    w.put("documents", selected);
    if (embedding != null) w.put("embedding", embedding);
    w.put("mode", chat == null ? "MOCK" : "REAL");
    if (chat != null) w.put("chat", chat);
    w.put(
      "request",
      Map.of(
        "question",
        question.trim(),
        "documents",
        ids.stream().distinct().sorted().toList(),
        "mock",
        mock
      )
    );
    return w;
  }

  /**
   * 在会话中受理本轮提问，交给后台任务执行。
   */
  public Submitted ask(User user, String key, Ask body, String request) {
    conversation(user, body.conversationId());
    var w = prepare(user, body.question(), body.documentIds(), body.externalConsent(), body.mock());
    w.put("conversationId", body.conversationId());
    var stable = new LinkedHashMap<>(map(w.get("request")));
    stable.put("conversationId", body.conversationId());
    w.put("request", stable);
    return tasks.submitWork(
      user,
      key,
      new Input(shorten(body.question().trim(), 100), body.question().trim(), "SUCCESS", 1),
      request,
      "RAG_ANSWER",
      w
    );
  }

  /**
   * 提交多文档分析任务，复用资料权限与任务调度。
   */
  public Submitted analyze(User user, String key, Analyze body, String request) {
    var w = prepare(user, body.question(), body.documentIds(), body.externalConsent(), body.mock());
    return tasks.submitWork(
      user,
      key,
      new Input(
        "多文档分析：" + shorten(body.question().trim(), 80),
        body.question().trim(),
        "SUCCESS",
        1
      ),
      request,
      "DOCUMENT_ANALYSIS",
      w
    );
  }

  /**
   * 按上限截取展示文本，避免过长内容占用列表或标题。
   */
  private String shorten(String s, int max) {
    return s.substring(0, Math.min(max, s.length()));
  }

  /**
   * 列出当前成员可访问的会话。
   */
  public List<Map<String, Object>> conversations(User user) {
    return jdbc.queryForList(
      "SELECT id,title,created_at createdAt,updated_at updatedAt FROM ai_conversation WHERE owner_id=? AND deleted=FALSE ORDER BY updated_at DESC,id DESC LIMIT 100",
      user.id
    );
  }

  /**
   * 创建当前成员名下的新会话并返回标识。
   */
  public String createConversation(User user) {
    String id = UUID.randomUUID().toString();
    jdbc.update("INSERT INTO ai_conversation(id,owner_id,title) VALUES(?,?,'新对话')", id, user.id);
    return id;
  }

  /**
   * 读取当前成员名下的有效会话。
   */
  private Map<String, Object> conversation(User user, String id) {
    return jdbc
      .queryForList(
        "SELECT id,title FROM ai_conversation WHERE id=? AND owner_id=? AND deleted=FALSE",
        id,
        user.id
      )
      .stream()
      .findFirst()
      .orElseThrow(() -> new ApiException(404, "CONVERSATION_NOT_FOUND", "会话不存在或无权访问"));
  }

  /**
   * 组合会话及历史轮次，供页面恢复上下文。
   */
  public Map<String, Object> conversationDetail(User user, String id) {
    var c = conversation(user, id);
    List<Map<String, Object>> turns = new ArrayList<>();
    for (var row : jdbc.queryForList(
      "SELECT task_id,question FROM ai_chat_turn WHERE conversation_id=? ORDER BY created_at,id",
      id
    )) {
      String taskId = (String) row.get("task_id");
      Map<String, Object> turn = new LinkedHashMap<>();
      turn.put("question", row.get("question"));
      turn.put("taskId", taskId);
      try {
        turn.put("detail", tasks.detail(user, taskId));
      } catch (ApiException error) {
        if (error.status != 410 && error.status != 404) throw error;
        turn.put("unavailable", true);
      }
      turns.add(turn);
    }
    return Map.of("id", id, "title", c.get("title"), "turns", turns);
  }

  /**
   * 标记会话删除，并按既有任务规则处理关联内容。
   */
  @Transactional
  public void deleteConversation(User user, String id) {
    conversation(user, id);
    for (var row : jdbc.queryForList(
      "SELECT task_id FROM ai_chat_turn WHERE conversation_id=?",
      id
    ))
      tasks.cancel(user, (String) row.get("task_id"), "conversation-delete");
    jdbc.update("UPDATE ai_conversation SET deleted=TRUE WHERE id=?", id);
  }
}
