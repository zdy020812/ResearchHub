package com.researchhub.website;

import com.researchhub.common.ApiException;
import java.net.URI;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;

/** 保存个人学习网址；所有读写操作均以当前登录用户 ID 限制数据范围。 */
@Service
public class WebsiteService {

  public record Edit(String title, String url) {}

  public record Bookmark(long id, String title, String url) {}

  private final JdbcTemplate jdbc;

  public WebsiteService(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public List<Bookmark> list(long userId) {
    return jdbc.query(
      "SELECT id,title,url FROM website_bookmark WHERE user_id=? ORDER BY id",
      (r, n) -> new Bookmark(r.getLong("id"), r.getString("title"), r.getString("url")),
      userId
    );
  }

  public Bookmark create(long userId, Edit request) {
    Edit edit = normalize(request);
    var keys = new GeneratedKeyHolder();
    try {
      jdbc.update(connection -> {
        var statement = connection.prepareStatement(
          "INSERT INTO website_bookmark(user_id,title,url,url_hash) VALUES(?,?,?,SHA2(?,256))",
          Statement.RETURN_GENERATED_KEYS
        );
        statement.setLong(1, userId);
        statement.setString(2, edit.title());
        statement.setString(3, edit.url());
        statement.setString(4, edit.url());
        return statement;
      }, keys);
    } catch (DuplicateKeyException e) {
      throw duplicate();
    }
    return new Bookmark(keys.getKey().longValue(), edit.title(), edit.url());
  }

  public Bookmark update(long userId, long id, Edit request) {
    Edit edit = normalize(request);
    int changed;
    try {
      changed = jdbc.update(
        "UPDATE website_bookmark SET title=?,url=?,url_hash=SHA2(?,256) WHERE user_id=? AND id=?",
        edit.title(),
        edit.url(),
        edit.url(),
        userId,
        id
      );
    } catch (DuplicateKeyException e) {
      throw duplicate();
    }
    if (
      changed == 0 &&
      jdbc.queryForObject(
        "SELECT COUNT(*) FROM website_bookmark WHERE user_id=? AND id=?",
        Long.class,
        userId,
        id
      ) == 0
    ) throw missing();
    return new Bookmark(id, edit.title(), edit.url());
  }

  public void delete(long userId, long id) {
    if (jdbc.update("DELETE FROM website_bookmark WHERE user_id=? AND id=?", userId, id) == 0) {
      throw missing();
    }
  }

  /** 只接收普通 HTTP(S) 链接，并统一域名、默认端口与空路径。 */
  private Edit normalize(Edit edit) {
    String raw = edit == null || edit.url() == null ? "" : edit.url().strip();
    if (raw.isEmpty() || raw.length() > 2048 || raw.indexOf('\\') >= 0) throw invalidUrl();
    URI uri;
    try {
      uri = URI.create(
        raw.matches("(?s)^[a-zA-Z][a-zA-Z0-9+.-]*://.*") ? raw : "https://" + raw
      ).normalize();
    } catch (IllegalArgumentException e) {
      throw invalidUrl();
    }
    String scheme = uri.getScheme();
    String host = uri.getHost();
    if (scheme == null || host == null || uri.getRawUserInfo() != null || uri.getPort() > 65535) {
      throw invalidUrl();
    }
    scheme = scheme.toLowerCase(Locale.ROOT);
    if (!scheme.equals("http") && !scheme.equals("https")) throw invalidUrl();
    host = host.toLowerCase(Locale.ROOT);
    int port = uri.getPort();
    String authority = host;
    if (
      port != -1 &&
      !(scheme.equals("http") && port == 80) &&
      !(scheme.equals("https") && port == 443)
    ) {
      authority += ":" + port;
    }
    String path = uri.getRawPath();
    String url = URI.create(
      scheme +
        "://" +
        authority +
        (path.isEmpty() ? "/" : path) +
        (uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery()) +
        (uri.getRawFragment() == null ? "" : "#" + uri.getRawFragment())
    ).toASCIIString();
    if (url.length() > 2048) throw invalidUrl();
    String title = edit.title() == null ? "" : edit.title().strip();
    if (title.length() > 80) throw new ApiException(
      400,
      "INVALID_WEBSITE",
      "标签名称不能超过 80 个字符"
    );
    if (title.isEmpty()) title = host.substring(0, Math.min(host.length(), 80));
    return new Edit(title, url);
  }

  private ApiException invalidUrl() {
    return new ApiException(
      400,
      "INVALID_WEBSITE",
      "请输入有效且不含登录凭据的 HTTP 或 HTTPS 网址（最多 2048 字符）"
    );
  }

  private ApiException duplicate() {
    return new ApiException(409, "DUPLICATE_WEBSITE", "该网址已收藏");
  }

  private ApiException missing() {
    return new ApiException(404, "WEBSITE_NOT_FOUND", "网页收藏不存在");
  }
}
