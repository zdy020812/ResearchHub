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

@Repository
public class DocumentRepository {
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final com.researchhub.ai.ModelService models;

  public DocumentRepository(JdbcTemplate jdbc, ObjectMapper json,com.researchhub.ai.ModelService models) {
    this.jdbc = jdbc;
    this.json = json;this.models=models;
  }

  public Access access(long id) {
    return jdbc
        .query(
            "SELECT id,owner_id,visibility,status,revision FROM document WHERE id=?",
            (r, n) ->
                new Access(
                    r.getLong(1), r.getLong(2), r.getString(3), r.getString(4), r.getLong(5)),
            id)
        .stream()
        .findFirst()
        .orElse(null);
  }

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
            revision)
        .stream()
        .findFirst()
        .orElse(null);
  }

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
          indexState(r.getLong("id"),r.getLong("revision")));
    } catch (java.io.IOException e) {
      throw new IllegalStateException("Invalid document tags", e);
    }
  }

  public String indexState(long id,long revision){
    var rows=jdbc.queryForList("SELECT i.state,i.revision,i.embedding_json,t.status,v.format FROM document_index i JOIN ai_task t ON t.id=i.task_id JOIN document_version v ON v.document_id=i.document_id AND v.version=1 WHERE i.document_id=?",id);
    if(rows.isEmpty())return "NOT_INDEXED";
    var row=rows.get(0);if(((Number)row.get("revision")).longValue()!=revision)return "STALE";
    if(List.of("CREATED","QUEUED","RETRY_WAIT").contains(row.get("status")))return "QUEUED";
    if(List.of("RUNNING","CANCEL_REQUESTED").contains(row.get("status")))return "INDEXING";
    if("READY".equals(row.get("state")))try {
      var saved=json.readValue(row.get("embedding_json").toString(),new TypeReference<Map<String,Object>>(){});
      if(!Integer.valueOf(2).equals(saved.get("pipelineVersion")))return "STALE";
      if("MARKDOWN".equals(row.get("format"))&&!Integer.valueOf(3).equals(saved.get("markdownVersion")))return "STALE";
      if(!models.configuration((String)saved.get("id"),false).get("fingerprint").equals(saved.get("fingerprint")))return "STALE";
    }catch(Exception e){return "STALE";}
    return (String)row.get("state");
  }
  public void invalidateIndex(long id){
    jdbc.update("INSERT INTO vector_cleanup(document_id,generation) SELECT document_id,generation FROM document_index WHERE document_id=?",id);
    jdbc.update("UPDATE document_index SET state='STALE' WHERE document_id=?",id);
  }

  public long insert(User owner, String visibility, Edit edit, String hash, FileInfo file) {
    KeyHolder keys = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          PreparedStatement ps =
              connection.prepareStatement(
                  """
INSERT INTO document(owner_id,visibility,title,authors,publication_year,description,tags,sha256)
VALUES(?,?,?,?,?,?,?,?)
""",
                  Statement.RETURN_GENERATED_KEYS);
          ps.setLong(1, owner.id);
          ps.setString(2, visibility);
          ps.setString(3, edit.title().trim());
          ps.setString(4, edit.authors());
          ps.setObject(5, edit.publicationYear());
          ps.setString(6, edit.description());
          ps.setString(7, tags(edit.tags()));
          ps.setString(8, hash);
          return ps;
        },
        keys);
    long id = keys.getKey().longValue();
    jdbc.update(
        "INSERT INTO"
            + " document_version(document_id,object_key,original_name,format,size_bytes,page_count)"
            + " VALUES(?,?,?,?,?,?)",
        id,
        file.objectKey(),
        file.originalName(),
        file.format(),
        file.sizeBytes(),
        file.pageCount());
    return id;
  }

  private String tags(List<String> tags) {
    try {
      return json.writeValueAsString(tags);
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  public int edit(long id, Edit edit) {
    return jdbc.update(
        "UPDATE document SET"
            + " title=?,authors=?,publication_year=?,description=?,tags=?,revision=revision+1 WHERE"
            + " id=? AND revision=? AND status<>'DELETED'",
        edit.title().trim(),
        edit.authors(),
        edit.publicationYear(),
        edit.description(),
        tags(edit.tags()),
        id,
        edit.revision());
  }

  public int status(long id, long revision, String status) {
    return jdbc.update(
        "UPDATE document SET status=?,revision=revision+1 WHERE id=? AND revision=? AND"
            + " status<>'DELETED'",
        status,
        id,
        revision);
  }

  public FileInfo file(long id) {
    return jdbc
        .query(
            "SELECT object_key,original_name,format,size_bytes,page_count FROM document_version"
                + " WHERE document_id=? AND version=1",
            (r, n) ->
                new FileInfo(
                    r.getString(1),
                    r.getString(2),
                    r.getString(3),
                    r.getLong(4),
                    (Integer) r.getObject(5)),
            id)
        .stream()
        .findFirst()
        .orElseThrow();
  }

  public boolean favorite(long uid, long id) {
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM document_favorite WHERE user_id=? AND document_id=?",
            Long.class,
            uid,
            id)
        > 0;
  }

  public void favorite(long uid, long id, boolean on) {
    if (on)
      jdbc.update("INSERT IGNORE INTO document_favorite(user_id,document_id) VALUES(?,?)", uid, id);
    else jdbc.update("DELETE FROM document_favorite WHERE user_id=? AND document_id=?", uid, id);
  }

  public record Rows(List<Metadata> items, long total) {}

  public Rows list(
      User user, String scope, String search, String tag, boolean favorites, int page, int size) {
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
    long total =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM document d WHERE " + where, Long.class, args.toArray());
    List<Object> paging = new ArrayList<>(args);
    paging.add(size);
    paging.add((page - 1L) * size);
    List<Metadata> items =
        jdbc.query(
            "SELECT d.*,v.original_name,v.format,v.size_bytes,v.page_count FROM document d JOIN"
                + " document_version v ON v.document_id=d.id AND v.version=1 WHERE "
                + where
                + " ORDER BY d.id DESC LIMIT ? OFFSET ?",
            (r, n) -> map(r),
            paging.toArray());
    return new Rows(items, total);
  }

  private String scopeWhere(User user, String scope, List<Object> args) {
    if (scope.equals("public")) return "d.visibility='PUBLIC' AND d.status='ACTIVE'";
    if (scope.equals("admin")) return "d.visibility='PUBLIC' AND d.status<>'DELETED'";
    args.add(user.id);
    return "d.visibility='PRIVATE' AND d.owner_id=? AND d.status='ACTIVE'";
  }

  public List<String> allTags(User user, String scope) {
    List<Object> args = new ArrayList<>();
    String where = scopeWhere(user, scope, args);
    // 聚合当前可见资料库的全部标签，不受分页、搜索或收藏筛选影响。
    // 使用大小写敏感排序规则，与 JSON_CONTAINS 的精确标签匹配保持一致。
    return jdbc.queryForList(
        """
        SELECT DISTINCT jt.tag COLLATE utf8mb4_bin AS tag
        FROM document d, JSON_TABLE(d.tags, '$[*]' COLUMNS(tag VARCHAR(30) PATH '$')) AS jt
        """
            + " WHERE "
            + where
            + " AND jt.tag<>'' ORDER BY tag",
        String.class,
        args.toArray());
  }

  public void audit(long actor, String action, long documentId, String requestId) {
    jdbc.update(
        "INSERT INTO audit_log(actor_id,action,document_id,request_id) VALUES(?,?,?,?)",
        actor,
        action,
        documentId,
        requestId);
  }

  public void queueEviction(long id, long revision) {
    jdbc.update(
        "INSERT INTO document_cache_eviction(document_id,revision) VALUES(?,?)", id, revision);
  }

  public void queueFileCleanup(String key) {
    jdbc.update("INSERT INTO document_file_cleanup(object_key) VALUES(?)", key);
  }
}
