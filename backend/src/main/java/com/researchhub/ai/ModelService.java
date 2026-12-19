package com.researchhub.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import jakarta.validation.constraints.*;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 模型配置、启用选择与连接信息管理。区分 CHAT/EMBEDDING，用 SecretCipher 保存密钥；页面返回脱敏配置，内部工作按任务快照取得连接参数，避免配置切换改变已受理任务的含义。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class ModelService {

  // 编辑请求：字段约束由Bean Validation与服务层共同检查，revision用来检测旧页面覆盖。
  public record Edit(
    @NotBlank @Size(max = 80) String name,
    @Pattern(regexp = "CHAT|EMBEDDING") @NotNull String kind,
    @Pattern(regexp = "DEEPSEEK|DASHSCOPE|SILICONFLOW|MOONSHOT|ZHIPU|OPENAI_COMPATIBLE|LOCAL")
    @NotNull
    String provider,
    @Size(max = 300) String baseUrl,
    @NotBlank @Size(max = 160) String model,
    @Size(max = 600) String apiKey,
    @Min(1) Integer maxTokens,
    @Min(1) Long revision
  ) {}

  private final JdbcTemplate jdbc;
  private final SecretCipher cipher;
  private final ObjectMapper json;
  private final boolean testLocal;
  private final HttpClient http = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(8))
    .followRedirects(HttpClient.Redirect.NEVER)
    .build();

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public ModelService(
    JdbcTemplate jdbc,
    SecretCipher cipher,
    ObjectMapper json,
    @Value("${app.model-test-local:false}") boolean testLocal
  ) {
    this.jdbc = jdbc;
    this.cipher = cipher;
    this.json = json;
    this.testLocal = testLocal;
  }

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Map<String, Object> list() {
    return Map.of(
      "profiles",
      jdbc.query(
        "SELECT p.*,s.profile_id IS NOT NULL active FROM ai_model_profile p LEFT JOIN ai_model_selection s ON s.profile_id=p.id ORDER BY p.created_at,p.id",
        (r, n) -> {
          Map<String, Object> m = new LinkedHashMap<>();
          for (String k : List.of("id", "name", "kind", "provider", "model"))
            m.put(k, r.getString(k));
          m.put("baseUrl", r.getString("base_url"));
          m.put("keyHint", r.getString("secret_hint"));
          m.put("hasKey", r.getString("secret_cipher") != null);
          m.put("maxTokens", r.getInt("max_tokens"));
          m.put("revision", r.getLong("revision"));
          m.put("active", r.getBoolean("active"));
          return m;
        }
      ),
      "encryptionReady",
      cipher.ready()
    );
  }

  /**
   * 读取底层记录；不存在时按模块规则拒绝，锁参数决定是否使用行锁。
   */
  private Map<String, Object> row(String id) {
    return jdbc
      .queryForList("SELECT * FROM ai_model_profile WHERE id=?", id)
      .stream()
      .findFirst()
      .orElseThrow(() -> new ApiException(404, "MODEL_NOT_FOUND", "模型配置不存在"));
  }

  /**
   * 规范并校验模型服务地址，拒绝不符合连接策略的目标。
   */
  public String normalizeUrl(String provider, String raw) {
    if (provider.equals("LOCAL")) return "";
    try {
      URI uri = URI.create(raw == null ? "" : raw.trim());
      String host = uri.getHost();
      if (
        host == null ||
        uri.getUserInfo() != null ||
        uri.getQuery() != null ||
        uri.getFragment() != null
      ) throw new Exception();
      boolean local =
        testLocal &&
        Set.of("127.0.0.1", "localhost").contains(host) &&
        uri.getScheme().equals("http");
      if (!local) {
        if (
          !uri.getScheme().equals("https") || (uri.getPort() != -1 && uri.getPort() != 443)
        ) throw new Exception();
        for (var ip : InetAddress.getAllByName(host)) if (!publicAddress(ip)) throw new Exception();
      }
      return uri.toString().replaceAll("/+$", "");
    } catch (Exception e) {
      throw new ApiException(
        400,
        "BAD_MODEL_URL",
        "请填写公开 HTTPS API 地址，不支持内网地址、查询参数或重定向"
      );
    }
  }

  /**
   * 检查解析后的地址是否允许作为外部服务端点，过滤本地和内网等受限范围。
   */
  private boolean publicAddress(InetAddress ip) {
    if (
      ip.isAnyLocalAddress() ||
      ip.isLoopbackAddress() ||
      ip.isLinkLocalAddress() ||
      ip.isSiteLocalAddress() ||
      ip.isMulticastAddress()
    ) return false;
    byte[] bytes = ip.getAddress();
    int first = Byte.toUnsignedInt(bytes[0]),
      second = Byte.toUnsignedInt(bytes[1]);
    // Java 的 isSiteLocalAddress 不包含 IPv6 ULA、IPv4 共享地址等范围，连接测试也必须拦截。
    if (bytes.length == 16) return (
      (first & 0xe0) == 0x20 &&
      !(
        first == 0x20 &&
        second == 0x01 &&
        Byte.toUnsignedInt(bytes[2]) == 0x0d &&
        Byte.toUnsignedInt(bytes[3]) == 0xb8
      )
    );
    int third = Byte.toUnsignedInt(bytes[2]);
    return (
      first != 0 &&
      first < 224 &&
      !(first == 100 && second >= 64 && second <= 127) &&
      !(first == 198 && (second == 18 || second == 19 || (second == 51 && third == 100))) &&
      !(first == 192 && second == 0 && (third == 0 || third == 2)) &&
      !(first == 203 && second == 0 && third == 113)
    );
  }

  // 只保存密文和末四位提示；修改采用 revision 乐观锁，避免覆盖另一管理员的更新。
  /**
   * 校验并保存当前编辑内容，新增与修改由标识/版本等条件区分。
   */
  @Transactional
  public String save(User actor, String id, Edit edit, String requestId) {
    if (actor.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    if (edit.provider().equals("LOCAL") && !edit.kind().equals("EMBEDDING")) throw new ApiException(
      400,
      "BAD_MODEL_KIND",
      "本地模式仅用于 Embedding"
    );
    if (edit.provider().equals("DEEPSEEK") && !edit.kind().equals("CHAT")) throw new ApiException(
      400,
      "BAD_MODEL_KIND",
      "DeepSeek 此配置使用对话接口，请另选 Embedding 服务"
    );
    if (
      edit.provider().equals("LOCAL") &&
      !Set.of(
        "BAAI/bge-small-zh-v1.5",
        "BAAI/bge-small-en-v1.5",
        "sentence-transformers/paraphrase-multilingual-MiniLM-L12-v2"
      ).contains(edit.model())
    ) throw new ApiException(400, "BAD_LOCAL_MODEL", "请选择支持的本地 Embedding 模型");
    String url = normalizeUrl(edit.provider(), edit.baseUrl());
    String key = edit.apiKey() == null ? "" : edit.apiKey().trim();
    Map<String, Object> existing = id == null ? null : row(id);
    String target = id == null ? UUID.randomUUID().toString() : id;
    String encrypted = existing == null ? null : (String) existing.get("secret_cipher"),
      hint = existing == null ? "" : (String) existing.get("secret_hint");
    if (!key.isBlank()) {
      if (
        key.length() < 12 || key.chars().anyMatch(Character::isWhitespace)
      ) throw new ApiException(400, "BAD_MODEL_KEY", "API Key 格式无效");
      encrypted = cipher.encrypt(key, target);
      hint = "••••" + key.substring(key.length() - 4);
    }
    if (
      existing != null &&
      key.isBlank() &&
      !edit.provider().equals("LOCAL") &&
      (!edit.provider().equals(existing.get("provider")) || !url.equals(existing.get("base_url")))
    ) throw new ApiException(
      400,
      "MODEL_KEY_REQUIRED",
      "变更厂商或 API 地址时必须重新输入对应密钥"
    );
    if (!edit.provider().equals("LOCAL") && encrypted == null) throw new ApiException(
      400,
      "MODEL_KEY_REQUIRED",
      "请输入 API Key"
    );
    if (edit.provider().equals("LOCAL")) {
      encrypted = null;
      hint = "";
    }
    if (existing == null) jdbc.update(
      "INSERT INTO ai_model_profile(id,name,kind,provider,base_url,model,secret_cipher,secret_hint,max_tokens) VALUES(?,?,?,?,?,?,?,?,?)",
      target,
      edit.name().trim(),
      edit.kind(),
      edit.provider(),
      url,
      edit.model().trim(),
      encrypted,
      hint,
      edit.maxTokens() == null ? 1536 : edit.maxTokens()
    );
    else {
      if (
        jdbc.queryForObject(
          "SELECT COUNT(*) FROM ai_task WHERE status IN ('CREATED','QUEUED','RUNNING','RETRY_WAIT','CANCEL_REQUESTED') AND (JSON_UNQUOTE(JSON_EXTRACT(work_json,'$.chat.id'))=? OR JSON_UNQUOTE(JSON_EXTRACT(work_json,'$.embedding.id'))=?)",
          Integer.class,
          id,
          id
        ) > 0
      ) throw new ApiException(409, "MODEL_IN_USE", "该配置仍有任务使用，请等待结束或添加新配置");
      if (
        edit.revision() == null ||
        !edit.revision().equals(((Number) existing.get("revision")).longValue())
      ) throw new ApiException(409, "MODEL_CHANGED", "配置已被修改，请刷新后重试");
      if (!edit.kind().equals(existing.get("kind"))) throw new ApiException(
        400,
        "MODEL_KIND_IMMUTABLE",
        "配置用途不能修改，请新建配置"
      );
      if (
        jdbc.update(
          "UPDATE ai_model_profile SET name=?,provider=?,base_url=?,model=?,secret_cipher=?,secret_hint=?,max_tokens=?,revision=revision+1 WHERE id=? AND revision=?",
          edit.name().trim(),
          edit.provider(),
          url,
          edit.model().trim(),
          encrypted,
          hint,
          edit.maxTokens() == null ? 1536 : edit.maxTokens(),
          target,
          edit.revision()
        ) != 1
      ) throw new ApiException(409, "MODEL_CHANGED", "配置已更新");
      if (
        edit.kind().equals("EMBEDDING") &&
        (!edit.model().trim().equals(existing.get("model")) ||
          !url.equals(existing.get("base_url")) ||
          !edit.provider().equals(existing.get("provider")))
      ) invalidateEmbedding(target);
    }
    audit(actor, "MODEL_PROFILE_SAVE", requestId);
    return target;
  }

  // 用途为主键的一行保存当前选择：启用新配置时，原配置自然退出选择。
  /**
   * 切换启用配置；结合连接验证和事务逻辑理解失败时保留原项的规则。
   */
  @Transactional
  public void activate(User actor, String id, boolean enabled, String requestId) {
    if (actor.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    var profile = row(id);
    if (enabled) jdbc.update(
      "UPDATE ai_model_selection SET profile_id=? WHERE kind=?",
      id,
      profile.get("kind")
    );
    else jdbc.update("UPDATE ai_model_selection SET profile_id=NULL WHERE profile_id=?", id);
    audit(actor, "MODEL_PROFILE_ACTIVATE", requestId);
  }

  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  @Transactional
  public void delete(User actor, String id, String requestId) {
    if (actor.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    row(id);
    if (
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM ai_task WHERE status IN ('CREATED','QUEUED','RUNNING','RETRY_WAIT','CANCEL_REQUESTED') AND (JSON_UNQUOTE(JSON_EXTRACT(work_json,'$.chat.id'))=? OR JSON_UNQUOTE(JSON_EXTRACT(work_json,'$.embedding.id'))=?)",
        Integer.class,
        id,
        id
      ) > 0
    ) throw new ApiException(409, "MODEL_IN_USE", "配置仍有任务使用，请任务结束后删除");
    invalidateEmbedding(id);
    jdbc.update("DELETE FROM ai_model_profile WHERE id=?", id);
    audit(actor, "MODEL_PROFILE_DELETE", requestId);
  }

  /**
   * 读取当前有效项；返回值含义由调用场景区分配置选择与未结束打卡时段。
   */
  public Map<String, Object> active(String kind, boolean secret) {
    String id = jdbc
      .query(
        "SELECT profile_id FROM ai_model_selection WHERE kind=?",
        (r, n) -> r.getString(1),
        kind
      )
      .stream()
      .filter(Objects::nonNull)
      .findFirst()
      .orElse(null);
    return id == null ? null : configuration(id, secret);
  }

  /**
   * 读取某个模型配置，是否包含密钥由内部调用参数控制。
   */
  public Map<String, Object> configuration(String id, boolean secret) {
    var r = row(id);
    Map<String, Object> value = new LinkedHashMap<>();
    for (String k : List.of("id", "name", "kind", "provider", "model", "revision"))
      value.put(k, r.get(k));
    value.put("baseUrl", r.get("base_url"));
    value.put("maxTokens", r.get("max_tokens"));
    if (r.get("kind").equals("EMBEDDING")) {
      value.put("pipelineVersion", 2);
      value.put("markdownVersion", 3);
    }
    value.put(
      "fingerprint",
      AuthService.hash(
        r.get("provider") +
          "|" +
          r.get("base_url") +
          "|" +
          r.get("model") +
          (r.get("provider").equals("LOCAL") ? "|fastembed-0.7.4-mean" : "")
      )
    ); // 换 API Key 不改变向量空间。
    if (secret) {
      normalizeUrl((String) r.get("provider"), (String) r.get("base_url"));
      value.put("apiKey", cipher.decrypt((String) r.get("secret_cipher"), id));
    }
    return value;
  }

  /**
   * 根据已受理任务的快照取得配置，使执行不受后来切换启用项的影响。
   */
  public Map<String, Object> pinned(Map<String, Object> snapshot) {
    // 任务绑定受理时的配置版本，执行中不静默换厂商或凭据。
    var current = configuration((String) snapshot.get("id"), true);
    if (
      !current.get("revision").toString().equals(snapshot.get("revision").toString())
    ) throw new ApiException(409, "MODEL_CHANGED", "任务绑定的模型配置已修改，请重新提交");
    return current;
  }

  /**
   * 执行连接测试：本地模式检查配置，外部模式带凭据请求/models，限制响应大小并返回模型名称与诊断结果。
   */
  public Map<String, Object> connection(String id) {
    var c = configuration(id, true);
    if (c.get("provider").equals("LOCAL")) return Map.of(
      "ok",
      true,
      "message",
      "本地模型配置有效；首次索引会加载下载的权重",
      "models",
      List.of(c.get("model"))
    );
    try {
      var request = HttpRequest.newBuilder(URI.create(c.get("baseUrl") + "/models"))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization", "Bearer " + c.get("apiKey"))
        .GET()
        .build();
      var response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
      try (var body = response.body()) {
        if (response.statusCode() != 200) return Map.of(
          "ok",
          false,
          "message",
          "厂商返回 HTTP " + response.statusCode() + "，请检查凭据、地址或余额"
        );
        byte[] bytes = body.readNBytes(262145);
        if (bytes.length > 262144) throw new Exception();
        var root = json.readTree(bytes);
        List<String> names = new ArrayList<>();
        for (var model : root.path("data"))
          if (model.has("id")) names.add(model.get("id").asText());
        return Map.of(
          "ok",
          true,
          "message",
          names.contains(c.get("model")) ? "连接成功，模型可用" : "连接成功，请核对填写的模型名称",
          "models",
          names
        );
      }
    } catch (Exception e) {
      return Map.of("ok", false, "message", "连接暂不可用，请检查 API 地址、网络或厂商配置");
    }
  }

  /**
   * 使依赖已变更向量配置的索引失效，避免把不兼容的向量混用。
   */
  private void invalidateEmbedding(String id) {
    jdbc.update(
      "INSERT INTO vector_cleanup(document_id,generation) SELECT document_id,generation FROM document_index WHERE JSON_UNQUOTE(JSON_EXTRACT(embedding_json,'$.id'))=?",
      id
    );
    jdbc.update(
      "UPDATE document_index SET state='STALE' WHERE JSON_UNQUOTE(JSON_EXTRACT(embedding_json,'$.id'))=?",
      id
    );
  }

  /**
   * 记录操作者、动作和请求标识，供操作追踪；与普通调试日志用途不同。
   */
  private void audit(User actor, String action, String request) {
    jdbc.update(
      "INSERT INTO audit_log(actor_id,action,request_id) VALUES(?,?,?)",
      actor.id,
      action,
      request
    );
  }
}
