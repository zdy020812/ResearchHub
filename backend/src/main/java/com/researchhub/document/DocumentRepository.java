package com.researchhub.document;

import static com.researchhub.document.Documents.*;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.researchhub.user.User;
import java.sql.*;
import java.util.*;
import org.springframework.jdbc.core.*;
import org.springframework.jdbc.support.*;
import org.springframework.stereotype.Repository;

/**
 * 文档模块的 JDBC 持久化层。将 SQL 行映射成 record，集中处理查询、版本更新、收藏与清理任务。WHERE 条件中的用户范围和 revision 是理解权限与并发修改的关键。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Repository
public class DocumentRepository {

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final com.researchhub.ai.ModelService models;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public DocumentRepository(
    JdbcTemplate jdbc,
    ObjectMapper json,
    com.researchhub.ai.ModelService models
  ) {
    this.jdbc = jdbc;
    this.json = json;
    this.models = models;
  }

  /**
   * 公共文档的成员范围条件。所有直接读取文档的模块复用同一规则，
   * role 与 member 仅由调用端传入固定 SQL 表达式或参数占位符。
   */
  public static String publicAudienceSql(String role, String member) {
    return (
      "(d.public_scope='ALL' OR " +
      role +
      "=1 OR EXISTS(" +
      "SELECT 1 FROM document_audience_member am WHERE am.document_id=d.id AND am.user_id=" +
      member +
      "))"
    );
  }

  /** 读取文档的实时访问事实，判断当前成员是否拥有公共文档授权。 */
  public Access access(long id, User user) {
    return jdbc
      .query(
        "SELECT d.id,d.owner_id,d.visibility,d.status,d.revision," +
          publicAudienceSql("?", "?") +
          " AS public_allowed FROM document d WHERE d.id=?",
        (r, n) ->
          new Access(
            r.getLong(1),
            r.getLong(2),
            r.getString(3),
            r.getString(4),
            r.getLong(5),
            r.getBoolean(6)
          ),
        user.role,
        user.id,
        id
      )
      .stream()
      .findFirst()
      .orElse(null);
  }

  /**
   * 读取文档展示元数据，区别于原文件内容与访问控制事实。
   */
  public Metadata metadata(long id, long revision) {
    return jdbc
      .query(
        """
        SELECT d.*,v.original_name,v.format,v.size_bytes,v.page_count FROM document d
        JOIN document_version v ON v.document_id=d.id AND v.version=1
        WHERE d.id=? AND d.revision=? AND d.status<>'DELETED'
        """,
        (r, n) -> map(r),
        id,
        revision
      )
      .stream()
      .findFirst()
      .orElse(null);
  }

  /**
   * 把底层行/通用数据转换为模块需要的类型。
   */
  private Metadata map(ResultSet r) throws SQLException {
    try {
      return new Metadata(
        r.getLong("id"),
        r.getLong("owner_id"),
        r.getString("visibility"),
        r.getString("status"),
        r.getString("title"),
        r.getString("authors"),
        (Integer) r.getObject("publication_year"),
        r.getString("description"),
        json.readValue(r.getString("tags"), new TypeReference<List<String>>() {}),
        r.getLong("revision"),
        r.getObject("created_at", java.time.LocalDateTime.class) + "Z",
        r.getObject("updated_at", java.time.LocalDateTime.class) + "Z",
        r.getString("original_name"),
        r.getString("format"),
        r.getLong("size_bytes"),
        (Integer) r.getObject("page_count"),
        indexState(r.getLong("id"), r.getLong("revision"))
      );
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Invalid document tags", e);
    }
  }

  /**
   * 读取与文档当前版本对应的索引状态。
   */
  public String indexState(long id, long revision) {
    var rows = jdbc.queryForList(
      "SELECT i.state,i.revision,i.embedding_json,t.status,v.format FROM document_index i JOIN ai_task t ON t.id=i.task_id JOIN document_version v ON v.document_id=i.document_id AND v.version=1 WHERE i.document_id=?",
      id
    );
    if (rows.isEmpty()) return "NOT_INDEXED";
    var row = rows.get(0);
    if (((Number) row.get("revision")).longValue() != revision) return "STALE";
    if (List.of("CREATED", "QUEUED", "RETRY_WAIT").contains(row.get("status"))) return "QUEUED";
    if (List.of("RUNNING", "CANCEL_REQUESTED").contains(row.get("status"))) return "INDEXING";
    if ("READY".equals(row.get("state"))) try {
      var saved = json.readValue(
        row.get("embedding_json").toString(),
        new TypeReference<Map<String, Object>>() {}
      );
      if (!Integer.valueOf(2).equals(saved.get("pipelineVersion"))) return "STALE";
      if (
        "MARKDOWN".equals(row.get("format")) &&
        !Integer.valueOf(3).equals(saved.get("markdownVersion"))
      ) return "STALE";
      if (
        !models
          .configuration((String) saved.get("id"), false)
          .get("fingerprint")
          .equals(saved.get("fingerprint"))
      ) return "STALE";
    } catch (Exception e) {
      return "STALE";
    }
    return (String) row.get("state");
  }

  /**
   * 使旧索引失效，防止变更后的文档继续使用旧证据。
   */
  public void invalidateIndex(long id) {
    jdbc.update(
      "INSERT INTO vector_cleanup(document_id,generation) SELECT document_id,generation FROM document_index WHERE document_id=?",
      id
    );
    jdbc.update("UPDATE document_index SET state='STALE' WHERE document_id=?", id);
  }

  /**
   * 执行插入并取得生成主键，调用者用它关联后续记录。
   */
  public long insert(User owner, String visibility, Edit edit, String hash, FileInfo file) {
    KeyHolder keys = new GeneratedKeyHolder();
    jdbc.update(connection -> {
      PreparedStatement ps = connection.prepareStatement(
        """
        INSERT INTO document(owner_id,visibility,title,authors,publication_year,description,tags,sha256)
        VALUES(?,?,?,?,?,?,?,?)
        """,
        Statement.RETURN_GENERATED_KEYS
      );
      ps.setLong(1, owner.id);
      ps.setString(2, visibility);
      ps.setString(3, edit.title().trim());
      ps.setString(4, edit.authors());
      ps.setObject(5, edit.publicationYear());
      ps.setString(6, edit.description());
      ps.setString(7, tags(edit.tags()));
      ps.setString(8, hash);
      return ps;
    }, keys);
    long id = keys.getKey().longValue();
    jdbc.update(
      "INSERT INTO" +
        " document_version(document_id,object_key,original_name,format,size_bytes,page_count)" +
        " VALUES(?,?,?,?,?,?)",
      id,
      file.objectKey(),
      file.originalName(),
      file.format(),
      file.sizeBytes(),
      file.pageCount()
    );
    return id;
  }

  /** 范围独立于展示缓存和原文版本；授权名单仅提供给管理员。 */
  public Audience audience(long id, boolean includeMembers) {
    // 单条查询读取范围和名单，确保管理员得到同一次授权变更的完整快照。
    String sql =
      "SELECT d.public_scope,d.audience_revision," +
      (includeMembers
        ? "am.user_id FROM document d LEFT JOIN document_audience_member am ON am.document_id=d.id"
        : "NULL AS user_id FROM document d") +
      " WHERE d.id=? AND d.visibility='PUBLIC'" +
      (includeMembers ? " ORDER BY am.user_id" : "");
    return jdbc.query(
      sql,
      result -> {
        if (!result.next()) return null;
        String scope = result.getString(1);
        long revision = result.getLong(2);
        List<Long> members = new ArrayList<>();
        do {
          long member = result.getLong(3);
          if (!result.wasNull()) members.add(member);
        } while (result.next());
        return new Audience(scope, members, revision);
      },
      id
    );
  }

  /** 管理员选择成员时可查看已停用账号，便于修改历史授权名单。 */
  public List<MemberOption> audienceMembers() {
    return jdbc.query(
      "SELECT id,nickname,email,status FROM app_user ORDER BY nickname,id",
      (r, n) -> new MemberOption(r.getLong(1), r.getString(2), r.getString(3), r.getInt(4) == 1)
    );
  }

  public boolean membersExist(List<Long> ids) {
    if (ids.isEmpty()) return true;
    String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
    return (
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM app_user WHERE id IN (" + placeholders + ")",
        Long.class,
        ids.toArray()
      ) == ids.size()
    );
  }

  /** 通过独立修订号锁定授权变更，名单替换与范围更新在同一事务内完成。 */
  public int updateAudience(long id, Audience audience) {
    int changed = jdbc.update(
      "UPDATE document SET public_scope=?,audience_revision=audience_revision+1 " +
        "WHERE id=? AND visibility='PUBLIC' AND status<>'DELETED' AND audience_revision=?",
      audience.scope(),
      id,
      audience.revision()
    );
    if (changed == 1) replaceAudienceMembers(id, audience.memberIds());
    return changed;
  }

  /** 新导入的公共文档使用同一授权数据结构，在首次事务提交前配置好范围。 */
  public void initializeAudience(long id, Audience audience) {
    jdbc.update("UPDATE document SET public_scope=? WHERE id=?", audience.scope(), id);
    replaceAudienceMembers(id, audience.memberIds());
  }

  private void replaceAudienceMembers(long id, List<Long> members) {
    jdbc.update("DELETE FROM document_audience_member WHERE document_id=?", id);
    for (long member : members)
      jdbc.update(
        "INSERT INTO document_audience_member(document_id,user_id) VALUES(?,?)",
        id,
        member
      );
  }

  /**
   * 读取或规范化当前可用标签；查看参数类型区分查询、请求清洗与 JSON 转换。
   */
  private String tags(List<String> tags) {
    try {
      return json.writeValueAsString(tags);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * 更新已有记录，注意版本检查、权限及后续缓存/投影刷新。
   */
  public int edit(long id, Edit edit) {
    return jdbc.update(
      "UPDATE document SET" +
        " title=?,authors=?,publication_year=?,description=?,tags=?,revision=revision+1 WHERE" +
        " id=? AND revision=? AND status<>'DELETED'",
      edit.title().trim(),
      edit.authors(),
      edit.publicationYear(),
      edit.description(),
      tags(edit.tags()),
      id,
      edit.revision()
    );
  }

  /**
   * 更新账号启停/文档发布状态；只写入该接口允许修改的状态字段。
   */
  public int status(long id, long revision, String status) {
    return jdbc.update(
      "UPDATE document SET status=?,revision=revision+1 WHERE id=? AND revision=? AND" +
        " status<>'DELETED'",
      status,
      id,
      revision
    );
  }

  /**
   * 读取计算任务或文档所需文件信息，调用前后仍需验证当前授权。
   */
  public FileInfo file(long id) {
    return jdbc
      .query(
        "SELECT object_key,original_name,format,size_bytes,page_count FROM document_version" +
          " WHERE document_id=? AND version=1",
        (r, n) ->
          new FileInfo(
            r.getString(1),
            r.getString(2),
            r.getString(3),
            r.getLong(4),
            (Integer) r.getObject(5)
          ),
        id
      )
      .stream()
      .findFirst()
      .orElseThrow();
  }

  /**
   * 读取、设置或取消收藏关系，具体操作由参数决定。
   */
  public boolean favorite(long uid, long id) {
    return (
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM document_favorite WHERE user_id=? AND document_id=?",
        Long.class,
        uid,
        id
      ) > 0
    );
  }

  /**
   * 读取、设置或取消收藏关系，具体操作由参数决定。
   */
  public void favorite(long uid, long id, boolean on) {
    if (on) jdbc.update(
      "INSERT IGNORE INTO document_favorite(user_id,document_id) VALUES(?,?)",
      uid,
      id
    );
    else jdbc.update("DELETE FROM document_favorite WHERE user_id=? AND document_id=?", uid, id);
  }

  public record Rows(List<Metadata> items, long total) {}

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Rows list(
    User user,
    String scope,
    String search,
    String tag,
    boolean favorites,
    int page,
    int size
  ) {
    List<Object> args = new ArrayList<>();
    String where = scopeWhere(user, scope, args);
    if (!search.isBlank()) {
      where += " AND (LOCATE(?,d.title)>0 OR LOCATE(?,d.authors)>0 OR LOCATE(?,d.description)>0)";
      args.add(search);
      args.add(search);
      args.add(search);
    }
    if (!tag.isBlank()) {
      where += " AND JSON_CONTAINS(d.tags,JSON_QUOTE(?))";
      args.add(tag);
    }
    if (favorites) {
      where +=
        " AND EXISTS(SELECT 1 FROM document_favorite f WHERE f.document_id=d.id AND f.user_id=?)";
      args.add(user.id);
    }
    long total = jdbc.queryForObject(
      "SELECT COUNT(*) FROM document d WHERE " + where,
      Long.class,
      args.toArray()
    );
    List<Object> paging = new ArrayList<>(args);
    paging.add(size);
    paging.add((page - 1L) * size);
    List<Metadata> items = jdbc.query(
      "SELECT d.*,v.original_name,v.format,v.size_bytes,v.page_count FROM document d JOIN" +
        " document_version v ON v.document_id=d.id AND v.version=1 WHERE " +
        where +
        " ORDER BY d.id DESC LIMIT ? OFFSET ?",
      (r, n) -> map(r),
      paging.toArray()
    );
    return new Rows(items, total);
  }

  /**
   * 构造私人/公共/管理查询范围，同时绑定参数。
   */
  private String scopeWhere(User user, String scope, List<Object> args) {
    if (scope.equals("public")) {
      args.add(user.role);
      args.add(user.id);
      return "d.visibility='PUBLIC' AND d.status='ACTIVE' AND " + publicAudienceSql("?", "?");
    }
    if (scope.equals("admin")) return "d.visibility='PUBLIC' AND d.status<>'DELETED'";
    args.add(user.id);
    return "d.visibility='PRIVATE' AND d.owner_id=? AND d.status='ACTIVE'";
  }

  /**
   * 查询当前可读资料范围内的标签集合。
   */
  public List<String> allTags(User user, String scope) {
    List<Object> args = new ArrayList<>();
    String where = scopeWhere(user, scope, args);
    // 聚合当前可见资料库的全部标签，不受分页、搜索或收藏筛选影响。
    // 使用大小写敏感排序规则，与 JSON_CONTAINS 的精确标签匹配保持一致。
    return jdbc.queryForList(
      """
      SELECT DISTINCT jt.tag COLLATE utf8mb4_bin AS tag
      FROM document d, JSON_TABLE(d.tags, '$[*]' COLUMNS(tag VARCHAR(30) PATH '$')) AS jt
      """ +
        " WHERE " +
        where +
        " AND jt.tag<>'' ORDER BY tag",
      String.class,
      args.toArray()
    );
  }

  /**
   * 记录操作者、动作和请求标识，供操作追踪；与普通调试日志用途不同。
   */
  public void audit(long actor, String action, long documentId, String requestId) {
    jdbc.update(
      "INSERT INTO audit_log(actor_id,action,document_id,request_id) VALUES(?,?,?,?)",
      actor,
      action,
      documentId,
      requestId
    );
  }

  /**
   * 持久化缓存清理意图，失败后可由后台重试。
   */
  public void queueEviction(long id, long revision) {
    jdbc.update(
      "INSERT INTO document_cache_eviction(document_id,revision) VALUES(?,?)",
      id,
      revision
    );
  }

  /**
   * 持久化原文件清理意图，避免临时磁盘异常丢失清理工作。
   */
  public void queueFileCleanup(String key) {
    jdbc.update("INSERT INTO document_file_cleanup(object_key) VALUES(?)", key);
  }
}
