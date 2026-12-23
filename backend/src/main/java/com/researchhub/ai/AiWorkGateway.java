package com.researchhub.ai;

import static com.researchhub.aitask.Tasks.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.aitask.*;
import com.researchhub.common.ApiException;
import com.researchhub.document.*;
import com.researchhub.user.User;
import java.time.*;
import java.util.*;
import java.util.regex.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** M4 和可靠调度的边界：只在 Java 权威鉴权后提供工作输入、证据及提交结果。 */
/**
 * 任务状态机与 RAG 业务之间的适配层。把已受理任务转换成 Worker 载荷，校验原文版本和证据，再把索引/回答结果落库。理解它可以串起 Java 任务、Python 计算与文档引用三条链路。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class AiWorkGateway {

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final ModelService models;
  private final TaskRepository tasks;
  private final String prefix;
  private final int tokenBudget, contextBytes;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AiWorkGateway(
    JdbcTemplate jdbc,
    ObjectMapper json,
    ModelService models,
    TaskRepository tasks,
    @Value("${app.redis-prefix}") String prefix,
    @Value("${app.ai-token-budget:500000}") int tokenBudget,
    @Value("${app.ai-context-max-bytes:196608}") int contextBytes
  ) {
    this.jdbc = jdbc;
    this.json = json;
    this.models = models;
    this.tasks = tasks;
    this.prefix = prefix;
    this.tokenBudget = tokenBudget;
    this.contextBytes = contextBytes;
  }

  /**
   * 读取任务持久化的业务工作载荷。
   */
  public Map<String, Object> work(Task task) {
    if (task.workJson() == null) return new LinkedHashMap<>();
    try {
      return json.readValue(task.workJson(), new TypeReference<LinkedHashMap<String, Object>>() {});
    } catch (Exception e) {
      throw new IllegalStateException("Invalid AI work record");
    }
  }

  /**
   * 把底层行/通用数据转换为模块需要的类型。
   */
  @SuppressWarnings("unchecked")
  public static Map<String, Object> map(Object value) {
    return value instanceof Map ? (Map<String, Object>) value : Map.of();
  }

  /**
   * 把通用对象集合转换为映射列表，供后续载荷组装使用。
   */
  @SuppressWarnings("unchecked")
  public static List<Map<String, Object>> maps(Object value) {
    return value instanceof List ? (List<Map<String, Object>>) value : List.of();
  }

  /**
   * 按当前协议把数值转换为所需整数类型，避免直接混用通用 Object。
   */
  public static long number(Object value) {
    return ((Number) value).longValue();
  }

  /**
   * 保存任务所对应的业务意图，使后台执行可以恢复。
   */
  public void intent(Task task) {
    var w = work(task);
    if (task.taskType().equals("RESEARCH_REPORT")) {
      jdbc.update(
        "INSERT INTO research_report(task_id,namespace,owner_id,title,kind) VALUES(?,?,?,?,?)",
        task.id(),
        prefix,
        task.userId(),
        w.get("reportTitle"),
        w.get("reportKind")
      );
    }
    if (task.taskType().equals("INDEX_DOCUMENT")) {
      var doc = map(w.get("document"));
      long id = number(doc.get("id"));
      jdbc.queryForList("SELECT id FROM document WHERE id=? FOR UPDATE", id);
      var rows = jdbc.queryForList(
        "SELECT i.task_id,t.status FROM document_index i JOIN ai_task t ON t.id=i.task_id WHERE i.document_id=? FOR UPDATE",
        id
      );
      if (
        !rows.isEmpty() && !Tasks.terminal((String) rows.get(0).get("status"))
      ) throw new ApiException(409, "INDEX_IN_PROGRESS", "该文档正在建立索引，请等待当前任务完成");
      if (!rows.isEmpty()) jdbc.update(
        "INSERT INTO vector_cleanup(document_id,generation) SELECT document_id,generation FROM document_index WHERE document_id=?",
        id
      );
      jdbc.update(
        "INSERT INTO document_index(document_id,revision,generation,task_id,state,embedding_json) VALUES(?,?,?,?,'QUEUED',?) ON DUPLICATE KEY UPDATE revision=VALUES(revision),generation=VALUES(generation),task_id=VALUES(task_id),state='QUEUED',embedding_json=VALUES(embedding_json),error_code=NULL,chunk_count=0",
        id,
        doc.get("revision"),
        doc.get("generation"),
        task.id(),
        tasks.encode(w.get("embedding"))
      );
    }
    if (task.taskType().equals("RAG_ANSWER")) {
      String conversation = (String) w.get("conversationId");
      if (
        jdbc
          .queryForList(
            "SELECT id FROM ai_conversation WHERE id=? AND owner_id=? AND deleted=FALSE FOR UPDATE",
            conversation,
            task.userId()
          )
          .isEmpty()
      ) throw new ApiException(404, "CONVERSATION_NOT_FOUND", "会话不存在");
      if (
        jdbc.queryForObject(
          "SELECT COUNT(*) FROM ai_chat_turn c JOIN ai_task t ON t.id=c.task_id WHERE c.conversation_id=? AND t.status IN ('CREATED','QUEUED','RUNNING','RETRY_WAIT','CANCEL_REQUESTED')",
          Integer.class,
          conversation
        ) > 0
      ) throw new ApiException(409, "TURN_RUNNING", "请等待当前回答结束，或先停止生成");
      jdbc.update(
        "INSERT INTO ai_chat_turn(id,conversation_id,task_id,question) VALUES(?,?,?,?)",
        UUID.randomUUID().toString(),
        conversation,
        task.id(),
        w.get("question")
      );
      jdbc.update(
        "UPDATE ai_conversation SET title=IF(title='新对话',?,title),updated_at=UTC_TIMESTAMP(6) WHERE id=?",
        ((String) w.get("question")).substring(
          0,
          Math.min(50, ((String) w.get("question")).length())
        ),
        conversation
      );
    }
  }

  /**
   * 取得当前任务或成员可访问的资料集合。
   */
  private List<Map<String, Object>> documents(Task task) {
    var w = work(task);
    return task.taskType().equals("INDEX_DOCUMENT")
      ? List.of(map(w.get("document")))
      : maps(w.get("documents"));
  }

  /**
   * 核对任务依赖的原文是否仍可读取且版本有效。
   */
  public boolean canRead(Task task) {
    // 历史回答与执行回调同样校验实时权限/版本，文档撤回后不能从旧任务绕过访问控制。
    if (task.taskType().equals("MOCK")) return true;
    // 实验修订为不可变快照，允许历史版本；删除实验后报告及旧任务必须同时失去读取能力。
    if (task.taskType().equals("RESEARCH_REPORT")) {
      for (var experiment : maps(work(task).get("experimentSources"))) {
        if (
          jdbc.queryForObject(
            "SELECT COUNT(*) FROM research_experiment WHERE namespace=? AND owner_id=? AND id=? AND deleted=FALSE",
            Integer.class,
            prefix,
            task.userId(),
            experiment.get("id")
          ) != 1
        ) return false;
      }
    }
    if (
      task.taskType().equals("RAG_ANSWER") &&
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM ai_conversation WHERE id=? AND owner_id=? AND deleted=FALSE",
        Integer.class,
        work(task).get("conversationId"),
        task.userId()
      ) != 1
    ) return false;
    for (var doc : documents(task)) {
      long id = number(doc.get("id")),
        revision = number(doc.get("revision"));
      if (
        jdbc.queryForObject(
          // 每次获取任务结果或原文证据时重新验证当前成员授权。
          "SELECT COUNT(*) FROM document d JOIN app_user u ON u.id=? AND u.status=1 " +
            "WHERE d.id=? AND d.revision=? AND d.status='ACTIVE' AND " +
            "((d.visibility='PRIVATE' AND d.owner_id=u.id) OR (d.visibility='PUBLIC' AND " +
            DocumentRepository.publicAudienceSql("u.role", "u.id") +
            "))",
          Integer.class,
          task.userId(),
          id,
          revision
        ) != 1
      ) return false;
      if (
        !task.taskType().equals("INDEX_DOCUMENT") &&
        jdbc.queryForObject(
          "SELECT COUNT(*) FROM document_index WHERE document_id=? AND revision=? AND generation=? AND state='READY'",
          Integer.class,
          id,
          revision,
          doc.get("generation")
        ) != 1
      ) return false;
    }
    return true;
  }

  /**
   * 执行原文可读性校验，失效时中断后续证据使用。
   */
  public void readable(Task task) {
    if (!canRead(task)) throw new ApiException(
      410,
      "SOURCE_CHANGED",
      "引用资料已变更或不可访问，请重新选择资料并提问"
    );
  }

  /**
   * 为 Worker 组装任务、模型与资料参数。
   */
  public Map<String, Object> payload(Task task) {
    if (task.taskType().equals("MOCK")) return null;
    readable(task);
    var w = work(task);
    w.put("type", task.taskType());
    if (w.containsKey("chat")) w.put("chat", models.pinned(map(w.get("chat"))));
    if (w.containsKey("embedding")) {
      var snapshot = map(w.get("embedding"));
      var current = models.configuration((String) snapshot.get("id"), true);
      if (!current.get("fingerprint").equals(snapshot.get("fingerprint"))) throw new ApiException(
        409,
        "EMBEDDING_CHANGED",
        "Embedding 配置已改变，请重新索引文档"
      );
      w.put("embedding", current);
    }
    // 历史上下文只取同一会话已完成、来源仍可读的轮次，避免私人历史跨用户泄露。
    if (task.taskType().equals("RAG_ANSWER")) w.put("history", history(task));
    return w;
  }

  /**
   * 读取历史记录；结果范围与排序由下方条件和数量限制决定。
   */
  private List<Map<String, Object>> history(Task task) {
    var w = work(task);
    List<Map<String, Object>> history = new ArrayList<>();
    for (var row : jdbc.queryForList(
      "SELECT c.task_id,c.question FROM ai_chat_turn c JOIN ai_task t ON t.id=c.task_id WHERE c.conversation_id=? AND t.status='SUCCEEDED' AND t.id<>? ORDER BY c.created_at DESC,c.id DESC LIMIT 3",
      w.get("conversationId"),
      task.id()
    )) {
      Task previous = tasks.find((String) row.get("task_id"), false);
      if (
        previous != null &&
        canRead(previous) &&
        documents(previous)
          .stream()
          .allMatch(old ->
            documents(task)
              .stream()
              .anyMatch(now -> number(old.get("id")) == number(now.get("id")))
          )
      ) history.add(
        Map.of(
          "question",
          row.get("question"),
          "answer",
          previous.result().substring(0, Math.min(1200, previous.result().length()))
        )
      );
    }
    Collections.reverse(history);
    return history;
  }

  /**
   * 记录计算任务已进入执行阶段的业务状态。
   */
  public void started(Task task) {
    if (task.taskType().equals("INDEX_DOCUMENT")) {
      if (task.attempt() > 1) {
        // 重试采用新的向量代次，避免上次失败的清理任务误删这次成功写入的向量。
        var w = work(task);
        var doc = new LinkedHashMap<>(map(w.get("document")));
        String generation = UUID.randomUUID().toString();
        jdbc.update(
          "INSERT INTO vector_cleanup(document_id,generation) VALUES(?,?)",
          doc.get("id"),
          doc.get("generation")
        );
        if (
          jdbc.update(
            "UPDATE document_index SET state='INDEXING',generation=?,error_code=NULL WHERE task_id=? AND generation=?",
            generation,
            task.id(),
            doc.get("generation")
          ) != 1
        ) throw new ApiException(409, "STALE_INDEX", "索引版本已失效");
        doc.put("generation", generation);
        w.put("document", doc);
        jdbc.update("UPDATE ai_task SET work_json=? WHERE id=?", tasks.encode(w), task.id());
      } else jdbc.update("UPDATE document_index SET state='INDEXING' WHERE task_id=?", task.id());
    }
    if (!task.taskType().equals("MOCK") && task.attempt() > 1) {
      // 外部流不能从半个 token 恢复。新尝试从检索重新开始，并发出权威快照清空旧增量。
      jdbc.update(
        "UPDATE ai_task SET output=NULL,progress=0,retrieval_json=NULL WHERE id=?",
        task.id()
      );
      jdbc.update("DELETE FROM ai_task_citation WHERE task_id=?", task.id());
      tasks.event(task.id(), "reset", Map.of("output", "", "result", ""));
    }
  }

  /**
   * 读取回答实际绑定的引用来源。
   */
  public List<Map<String, Object>> citations(Task task) {
    if (
      task.taskType().equals("MOCK") || task.taskType().equals("INDEX_DOCUMENT")
    ) return List.of();
    readable(task);
    return jdbc.query(
      "SELECT c.code,x.id,x.document_id,x.revision,x.generation,CASE WHEN s.id IS NULL THEN x.page ELSE s.page END page,CASE WHEN s.page IS NOT NULL THEN s.heading ELSE x.section END section,CASE WHEN s.page IS NOT NULL THEN s.anchor ELSE x.anchor END anchor,COALESCE(s.content,x.content) content,d.title FROM ai_task_citation c JOIN document_chunk x ON x.id=c.chunk_id JOIN document d ON d.id=x.document_id LEFT JOIN document_section s ON s.id=x.parent_id AND s.document_id=x.document_id AND s.revision=x.revision AND s.generation=x.generation WHERE c.task_id=? ORDER BY LENGTH(c.code),c.code",
      (r, n) -> {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", r.getString("code"));
        m.put("chunkId", r.getString("id"));
        m.put("documentId", r.getLong("document_id"));
        m.put("revision", r.getLong("revision"));
        m.put("page", r.getObject("page"));
        m.put("section", r.getString("section"));
        m.put("anchor", r.getString("anchor"));
        m.put("quote", r.getString("content"));
        m.put("title", r.getString("title"));
        return m;
      },
      task.id()
    );
  }

  /**
   * 校验候选片段与任务的资料范围，返回允许送入模型的证据。
   */
  public List<Map<String, Object>> evidence(Task task, List<String> candidates) {
    // 向量服务只返回候选 ID；以 SQL 权威文档范围重新校验，引用编号由 Java 生成。
    readable(task);
    var allowed = documents(task);
    var ids = candidates.stream().distinct().limit(48).toList();
    jdbc.update("DELETE FROM ai_task_citation WHERE task_id=?", task.id());
    int count = 0;
    Set<String> parents = new HashSet<>();
    for (String id : ids) {
      var rows = jdbc.queryForList(
        "SELECT id,document_id,revision,generation,parent_id FROM document_chunk WHERE id=?",
        id
      );
      if (rows.isEmpty()) continue;
      var chunk = rows.get(0);
      boolean valid = allowed
        .stream()
        .anyMatch(
          d ->
            number(d.get("id")) == number(chunk.get("document_id")) &&
            number(d.get("revision")) == number(chunk.get("revision")) &&
            d.get("generation").equals(chunk.get("generation"))
        );
      // 多个命中片段属于同一页/章节时只保留一个引用；生成使用完整父级内容，不截前 700 字。
      String parent = Objects.toString(chunk.get("parent_id"), id);
      if (valid && parents.add(parent)) jdbc.update(
        "INSERT INTO ai_task_citation(task_id,code,chunk_id) VALUES(?,?,?)",
        task.id(),
        "C" + ++count,
        id
      );
    }
    return citations(task);
  }

  /**
   * 提供当前任务使用的模型展示信息。
   */
  public Map<String, Object> modelInfo(Task task) {
    var w = work(task);
    var chat = map(w.get("chat"));
    var result = new LinkedHashMap<String, Object>();
    result.put("mode", w.getOrDefault("mode", "MOCK"));
    if (!chat.isEmpty()) {
      result.put("name", chat.get("name"));
      result.put("model", chat.get("model"));
      result.put("provider", chat.get("provider"));
    }
    var usage = jdbc.queryForList(
      "SELECT input_tokens,output_tokens FROM ai_model_usage WHERE task_id=? ORDER BY attempt DESC LIMIT 1",
      task.id()
    );
    if (!usage.isEmpty()) result.put("usage", usage.get(0));
    String retrieval = jdbc.queryForObject(
      "SELECT retrieval_json FROM ai_task WHERE id=?",
      String.class,
      task.id()
    );
    if (retrieval != null) try {
      var stats = json.readValue(retrieval, new TypeReference<Map<String, Object>>() {});
      result.put("retrieval", stats);
      if (Boolean.TRUE.equals(stats.get("systemReply"))) result.put("mode", "SYSTEM");
    } catch (Exception ignored) {}
    return result;
  }

  /**
   * 处理本次执行完成结果；先校验执行身份，再保存结果与最终状态。
   */
  public String finish(Task task, String result, Map<String, Object> data) {
    if (task.taskType().equals("MOCK")) return result;
    readable(task);
    if (task.taskType().equals("INDEX_DOCUMENT")) {
      var chunks = maps(data == null ? null : data.get("chunks"));
      if (chunks.isEmpty() || chunks.size() > 400) throw new ApiException(
        400,
        "BAD_INDEX_RESULT",
        "解析结果为空或超过文档上限"
      );
      var doc = map(work(task).get("document"));
      long id = number(doc.get("id"));
      if (
        "MARKDOWN".equals(doc.get("format")) &&
        !(data.get("markdownVersion") instanceof Number version && version.intValue() == 3)
      ) throw new ApiException(
        400,
        "BAD_INDEX_RESULT",
        "Markdown 解析器版本过旧，请升级 AI 服务后重新索引"
      );
      if (
        jdbc.queryForObject(
          "SELECT COUNT(*) FROM document_index WHERE document_id=? AND generation=? AND task_id=?",
          Integer.class,
          id,
          doc.get("generation"),
          task.id()
        ) != 1
      ) throw new ApiException(409, "STALE_INDEX", "索引版本已失效");
      var sections = maps(data == null ? null : data.get("sections"));
      if (sections.isEmpty() || sections.size() > 500) throw new ApiException(
        400,
        "BAD_INDEX_RESULT",
        "缺少结构化页码/章节，必须使用新版 Worker 重新索引"
      );
      jdbc.update("DELETE FROM document_chunk WHERE document_id=?", id);
      jdbc.update("DELETE FROM document_section WHERE document_id=?", id);
      int sectionOrdinal = 0;
      int sectionTotal = 0;
      Set<String> parents = new HashSet<>();
      for (var section : sections) {
        String parent = (String) section.get("id"),
          text = (String) section.get("text");
        if (
          parent == null ||
          !UUID.fromString(parent).toString().equals(parent) ||
          text == null ||
          text.isBlank() ||
          !parents.add(parent)
        ) throw new ApiException(400, "BAD_INDEX_RESULT", "父级证据格式无效");
        sectionTotal += text.length();
        if (sectionTotal > 350000) throw new ApiException(
          400,
          "INDEX_TOO_LARGE",
          "解析正文超出当前处理上限"
        );
        Object page = section.get("page");
        if (page != null && (number(page) < 1 || number(page) > 10000)) throw new ApiException(
          400,
          "BAD_INDEX_PAGE",
          "页码无效"
        );
        String heading = Objects.toString(section.get("section"), ""),
          anchor = Objects.toString(section.get("anchor"), "");
        jdbc.update(
          "INSERT INTO document_section(id,document_id,revision,generation,ordinal,page,heading,anchor,content) VALUES(?,?,?,?,?,?,?,?,?)",
          parent,
          id,
          doc.get("revision"),
          doc.get("generation"),
          sectionOrdinal++,
          page,
          heading.substring(0, Math.min(240, heading.length())),
          anchor.substring(0, Math.min(240, anchor.length())),
          text
        );
      }
      int ordinal = 0;
      int total = 0;
      for (var chunk : chunks) {
        String text = (String) chunk.get("text"),
          chunkId = (String) chunk.get("id");
        if (
          text == null ||
          text.isBlank() ||
          text.length() > 3000 ||
          !UUID.fromString(chunkId).toString().equals(chunkId)
        ) throw new ApiException(400, "BAD_INDEX_RESULT", "文档分块格式无效");
        total += text.length();
        if (total > 350000) throw new ApiException(
          400,
          "INDEX_TOO_LARGE",
          "解析正文超出当前处理上限"
        );
        Object page = chunk.get("page");
        if (page != null && (number(page) < 1 || number(page) > 10000)) throw new ApiException(
          400,
          "BAD_INDEX_PAGE",
          "页码无效"
        );
        String section = String.valueOf(chunk.getOrDefault("section", "")),
          anchor = String.valueOf(chunk.getOrDefault("anchor", ""));
        String parent = (String) chunk.get("parentId");
        if (!parents.contains(parent)) throw new ApiException(
          400,
          "BAD_INDEX_RESULT",
          "检索片段没有有效父级证据"
        );
        jdbc.update(
          "INSERT INTO document_chunk(id,document_id,revision,generation,ordinal,page,section,anchor,content,parent_id) VALUES(?,?,?,?,?,?,?,?,?,?)",
          chunkId,
          id,
          doc.get("revision"),
          doc.get("generation"),
          ordinal++,
          page,
          section.substring(0, Math.min(240, section.length())),
          anchor.substring(0, Math.min(240, anchor.length())),
          text,
          parent
        );
      }
      var diagnostics = new LinkedHashMap<String, Object>();
      diagnostics.put("pipelineVersion", 2);
      diagnostics.put("sections", sections.size());
      diagnostics.put("characters", sectionTotal);
      if ("MARKDOWN".equals(doc.get("format"))) {
        diagnostics.put("markdownVersion", 3);
        diagnostics.put("sourceComplete", Boolean.TRUE.equals(data.get("sourceComplete")));
        for (String key : List.of("sourceCharacters", "sourceSections"))
          if (
            data.get(key) instanceof Number n && n.longValue() >= 0 && n.longValue() <= 350000
          ) diagnostics.put(key, n.longValue());
      }
      jdbc.update(
        "UPDATE document_index SET state='READY',chunk_count=?,error_code=NULL,diagnostics_json=? WHERE task_id=?",
        chunks.size(),
        tasks.encode(diagnostics),
        task.id()
      );
      jdbc.update(
        "INSERT INTO document_cache_eviction(document_id,revision) VALUES(?,?)",
        id,
        doc.get("revision")
      );
    } else {
      var bound = citations(task);
      Set<String> codes = new HashSet<>();
      for (var c : bound) codes.add((String) c.get("code"));
      // 提供给模型的上下文与最后实际引用分开统计，只有本任务已鉴权的引用编号可进入覆盖记录。
      Set<String> provided = new HashSet<>();
      if (
        data != null && data.get("providedCodes") instanceof List<?> list
      ) for (Object code : list) if (code instanceof String s && codes.contains(s)) provided.add(s);
      Set<Long> providedDocuments = new HashSet<>();
      int providedCharacters = 0;
      for (var c : bound)
        if (provided.contains(c.get("code"))) {
          providedDocuments.add(number(c.get("documentId")));
          providedCharacters += c.get("quote").toString().length();
        }
      boolean system =
        data != null && Boolean.TRUE.equals(data.get("systemReply")) && bound.isEmpty();
      int totalSections = 0;
      for (var doc : documents(task))
        totalSections += jdbc.queryForObject(
          "SELECT COUNT(*) FROM document_section WHERE document_id=? AND revision=? AND generation=?",
          Integer.class,
          doc.get("id"),
          doc.get("revision"),
          doc.get("generation")
        );
      jdbc.update(
        "UPDATE ai_task SET retrieval_json=? WHERE id=?",
        tasks.encode(
          Map.of(
            "providedSections",
            provided.size(),
            "totalSections",
            totalSections,
            "providedDocuments",
            providedDocuments.size(),
            "providedCharacters",
            providedCharacters,
            "selectedDocuments",
            documents(task).size(),
            "complete",
            !system && totalSections > 0 && provided.size() == totalSections,
            "systemReply",
            system
          )
        ),
        task.id()
      );
      Matcher matcher = Pattern.compile("\\[(C[0-9]+)\\]").matcher(result);
      StringBuffer cleaned = new StringBuffer();
      Set<String> used = new HashSet<>();
      while (matcher.find()) {
        String code = matcher.group(1);
        boolean valid =
          codes.contains(code) &&
          (!task.taskType().equals("RESEARCH_REPORT") || provided.contains(code));
        if (valid) used.add(code);
        matcher.appendReplacement(
          cleaned,
          valid ? Matcher.quoteReplacement(matcher.group()) : "[无效引用已移除]"
        );
      }
      matcher.appendTail(cleaned);
      if (
        !(task.taskType().equals("RESEARCH_REPORT") ? provided : codes).isEmpty() && used.isEmpty()
      ) result = "模型未返回可验证的资料引用，当前回答不予展示。请更具体地提问，或重试。";
      else result = cleaned.toString();
      // 只保留实际引用；不存在的页码/文档 ID 不由模型自行创建。
      for (String code : codes)
        if (!used.contains(code)) jdbc.update(
          "DELETE FROM ai_task_citation WHERE task_id=? AND code=?",
          task.id(),
          code
        );
      if (data != null) {
        var usage = map(data.get("usage"));
        if (
          usage.get("prompt_tokens") instanceof Number in &&
          usage.get("completion_tokens") instanceof Number out &&
          in.longValue() >= 0 &&
          out.longValue() >= 0
        ) {
          jdbc.update(
            "UPDATE ai_model_usage SET input_tokens=?,output_tokens=?,reserved_tokens=? WHERE task_id=? AND attempt=?",
            in.longValue(),
            out.longValue(),
            Math.min(Integer.MAX_VALUE, in.longValue() + out.longValue()),
            task.id(),
            task.attempt()
          );
        }
      }
    }
    if (task.taskType().equals("RESEARCH_REPORT")) {
      // 报告正文与任务成功状态在同一数据库事务落地，迟到回调已由 TaskService 拒绝。
      int count = maps(work(task).get("experimentSources")).size();
      Matcher references = Pattern.compile("\\[(E[0-9]+)\\]").matcher(result);
      StringBuffer cleaned = new StringBuffer();
      while (references.find()) {
        boolean valid = false;
        for (int i = 1; i <= count; i++) if (references.group(1).equals("E" + i)) valid = true;
        references.appendReplacement(
          cleaned,
          valid ? Matcher.quoteReplacement(references.group()) : "[无效实验引用已移除]"
        );
      }
      references.appendTail(cleaned);
      result = cleaned.toString();
      jdbc.update(
        "UPDATE research_report SET body=?,reviewed=FALSE,updated_at=UTC_TIMESTAMP(6) WHERE task_id=?",
        result,
        task.id()
      );
    }
    if (!task.taskType().equals("INDEX_DOCUMENT")) jdbc.update(
      "UPDATE ai_task SET output=? WHERE id=?",
      result,
      task.id()
    );
    return result;
  }

  /**
   * 任务失败/取消等终态时回写对应 RAG 业务状态，避免索引或消息一直停留在执行中。
   */
  public void terminal(Task task, String status, String error) {
    if (task.taskType().equals("INDEX_DOCUMENT") && !status.equals("SUCCEEDED")) {
      jdbc.update(
        "UPDATE document_index SET state=?,error_code=? WHERE task_id=?",
        status,
        error,
        task.id()
      );
      jdbc.update(
        "INSERT INTO vector_cleanup(document_id,generation) SELECT document_id,generation FROM document_index WHERE task_id=?",
        task.id()
      );
    }
  }

  /**
   * 为模型调用执行配额/预算预留。
   */
  public void reserveModel(Task task) {
    // 调用方持有同一 namespace 的 SQL 行锁；先预占预算，成功收到 usage 后再用实际用量替换。
    var w = work(task);
    if (!"REAL".equals(w.get("mode"))) return;
    if (
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM ai_model_usage WHERE task_id=? AND attempt=?",
        Integer.class,
        task.id(),
        task.attempt()
      ) > 0
    ) return;
    // 输出预算随本次绑定的 maxTokens 增长；使用 long 加法，避免大配置值溢出后绕过每日预算。
    // 已绑定的证据是模型输入上界；小资料不按整个最大上下文预占，仍保留足够系统/JSON 开销。
    var bound = citations(task);
    long input = contextBytes;
    if (!bound.isEmpty()) {
      long bytes = tasks.encode(bound).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
      bytes += Objects.toString(w.get("question"), "")
        .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        .length;
      if (task.taskType().equals("RAG_ANSWER")) bytes += tasks
        .encode(history(task))
        .getBytes(java.nio.charset.StandardCharsets.UTF_8)
        .length;
      input = Math.min(contextBytes, bytes);
    }
    // 报告还会发送实验与对比工具的数据，预算按实际快照的字节数预留。
    if (task.taskType().equals("RESEARCH_REPORT")) {
      // 工具快照和证据按实际 JSON 字节数估算；系统提示与消息结构沿用下方 8192 的预留。
      long bytes = tasks.encode(w).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
      bytes += tasks.encode(bound).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
      input = Math.min(contextBytes, bytes);
    }
    long reserve = input + 8192L + number(map(w.get("chat")).get("maxTokens"));
    LocalDate day = LocalDate.now(ZoneOffset.UTC);
    long used = jdbc.queryForObject(
      "SELECT COALESCE(SUM(m.reserved_tokens),0) FROM ai_model_usage m JOIN ai_task t ON t.id=m.task_id WHERE t.queue_namespace=? AND m.started_at>=?",
      Long.class,
      prefix,
      java.sql.Timestamp.from(day.atStartOfDay(ZoneOffset.UTC).toInstant())
    );
    if (used + reserve > tokenBudget) throw new ApiException(
      429,
      "MODEL_TOKEN_BUDGET",
      "今日模型 Token 预算不足，请联系管理员"
    );
    jdbc.update(
      "INSERT INTO ai_model_usage(task_id,attempt,profile_id,reserved_tokens) VALUES(?,?,?,?)",
      task.id(),
      task.attempt(),
      map(w.get("chat")).get("id"),
      reserve
    );
  }
}
