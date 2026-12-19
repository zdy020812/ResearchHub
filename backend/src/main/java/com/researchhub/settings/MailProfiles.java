package com.researchhub.settings;

import com.researchhub.ai.SecretCipher;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import jakarta.validation.constraints.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 发件邮箱配置与启用状态管理。数据库保存加密授权码，切换前检查 SMTP 连接；选择状态使用行锁，失败时保留原启用项。Delivery 只供内部发送使用，对外展示必须走脱敏视图。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class MailProfiles {

  // 编辑请求：字段约束由Bean Validation与服务层共同检查，revision用来检测旧页面覆盖。
  public record Edit(
    @NotBlank @Size(max = 80) String name,
    @NotBlank String provider,
    @NotBlank @Email @Size(max = 254) String email,
    @Size(max = 253) String host,
    @Min(1) @Max(65535) Integer port,
    String security,
    @Size(max = 1024) String authorizationCode,
    @Min(1) Long revision
  ) {}

  public record Selection(boolean enabled, @NotNull @Min(1) Long revision) {}

  public record Preset(
    String provider,
    String label,
    String host,
    int port,
    String security,
    List<String> domains
  ) {}

  public static final List<Preset> PRESETS = List.of(
    new Preset("QQ", "QQ / Foxmail", "smtp.qq.com", 465, "SSL", List.of("qq.com", "foxmail.com")),
    new Preset("NETEASE_163", "网易 163", "smtp.163.com", 465, "SSL", List.of("163.com")),
    new Preset("NETEASE_126", "网易 126", "smtp.126.com", 465, "SSL", List.of("126.com")),
    new Preset("NETEASE_YEAH", "网易 Yeah", "smtp.yeah.net", 465, "SSL", List.of("yeah.net")),
    new Preset("CUSTOM", "其他 SMTP", "", 465, "SSL", List.of())
  );

  // 内部邮件发送参数，包含敏感凭据；toString专门脱敏，不能序列化给前端。
  public record Delivery(SmtpTransportFactory.Settings settings, String secret) {
    @Override
    public String toString() {
      return "MailDelivery[redacted]";
    }
  }

  private final JdbcTemplate jdbc;
  private final SecretCipher cipher;
  private final TransactionTemplate tx;
  private final SmtpTransportFactory transport;
  private final String namespace, legacyFrom;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public MailProfiles(
    JdbcTemplate jdbc,
    SecretCipher cipher,
    TransactionTemplate tx,
    SmtpTransportFactory transport,
    @Value("${app.redis-prefix}") String namespace,
    @Value("${app.mail-from}") String legacyFrom
  ) {
    this.jdbc = jdbc;
    this.cipher = cipher;
    this.tx = tx;
    this.transport = transport;
    this.namespace = namespace;
    this.legacyFrom = legacyFrom;
  }

  /**
   * 检查管理员身份，供管理操作复用权限边界。
   */
  private void admin(User actor) {
    if (actor.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
  }

  /**
   * 读取当前启用项/选择模式。
   */
  private Map<String, Object> selection() {
    return jdbc
      .queryForList("SELECT * FROM mail_selection WHERE namespace=?", namespace)
      .stream()
      .findFirst()
      .orElseGet(() -> Map.of("mode", "ENV"));
  }

  /**
   * 锁定共享配置选择行，将并发修改串行化。
   */
  private Map<String, Object> lock() {
    jdbc.update("INSERT IGNORE INTO mail_selection(namespace,mode) VALUES(?,'ENV')", namespace);
    return jdbc.queryForMap("SELECT * FROM mail_selection WHERE namespace=? FOR UPDATE", namespace);
  }

  /**
   * 读取底层记录；不存在时按模块规则拒绝，锁参数决定是否使用行锁。
   */
  private Map<String, Object> row(String id, boolean locked) {
    return jdbc
      .queryForList(
        "SELECT * FROM mail_profile WHERE id=? AND namespace=?" + (locked ? " FOR UPDATE" : ""),
        id,
        namespace
      )
      .stream()
      .findFirst()
      .orElseThrow(() -> new ApiException(404, "MAIL_PROFILE_NOT_FOUND", "邮箱配置不存在"));
  }

  /**
   * 比较请求版本与数据库版本；不同说明页面数据已经过时。
   */
  private void revision(Map<String, Object> row, Long expected) {
    if (
      expected == null || expected.longValue() != ((Number) row.get("revision")).longValue()
    ) throw new ApiException(409, "MAIL_PROFILE_CHANGED", "配置已被修改，请刷新后重试");
  }

  /**
   * 把数据库行转换为 SMTP 设置，敏感授权码另行解密。
   */
  private SmtpTransportFactory.Settings settings(Map<String, Object> row) {
    return new SmtpTransportFactory.Settings(
      (String) row.get("host"),
      ((Number) row.get("port")).intValue(),
      (String) row.get("email"),
      (String) row.get("security")
    );
  }

  /**
   * 用配置主密钥加密凭据，并绑定所属配置；只在服务端处理明文。
   */
  private String encrypt(String value, String id) {
    try {
      return cipher.encrypt(value, "mail:" + id);
    } catch (ApiException e) {
      throw new ApiException(
        503,
        "MAIL_SECRET_UNAVAILABLE",
        "邮件凭据无法加密，请检查服务端加密主密钥"
      );
    }
  }

  /**
   * 解密当前配置的凭据供内部连接使用，异常按业务规则转换。
   */
  private String decrypt(Map<String, Object> row) {
    try {
      return cipher.decrypt((String) row.get("secret_cipher"), "mail:" + row.get("id"));
    } catch (ApiException e) {
      throw new ApiException(
        503,
        "MAIL_SECRET_UNAVAILABLE",
        "邮件凭据无法读取，请检查服务端加密主密钥"
      );
    }
  }

  /**
   * 检查 SMTP 连接与认证是否通过；调用方据结果决定是否切换配置。
   */
  private void check(SmtpTransportFactory.Settings settings, String code) {
    try {
      transport.check(settings, code);
    } catch (Exception e) {
      throw new ApiException(
        400,
        "MAIL_CONNECTION_FAILED",
        "SMTP 连接或认证未通过，请检查服务是否开启、邮箱、授权码及网络；当前启用项保持不变"
      );
    }
  }

  /**
   * 仅返回可展示的邮箱配置字段、脱敏凭据标识与是否启用，不返回授权码明文。
   */
  private Map<String, Object> publicRow(Map<String, Object> row, Map<String, Object> selected) {
    var result = new LinkedHashMap<String, Object>();
    for (String key : List.of(
      "id",
      "name",
      "provider",
      "email",
      "host",
      "port",
      "security",
      "revision"
    ))
      result.put(key, row.get(key));
    result.put("hasSecret", true);
    result.put(
      "active",
      "DATABASE".equals(selected.get("mode")) && row.get("id").equals(selected.get("profile_id"))
    );
    return result;
  }

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Map<String, Object> list() {
    var selected = selection();
    return Map.of(
      "profiles",
      jdbc
        .queryForList(
          "SELECT * FROM mail_profile WHERE namespace=? ORDER BY created_at,id",
          namespace
        )
        .stream()
        .map(row -> publicRow(row, selected))
        .toList(),
      "mode",
      selected.get("mode"),
      "legacyFrom",
      legacyFrom,
      "presets",
      PRESETS,
      "encryptionReady",
      cipher.ready()
    );
  }

  /**
   * 校验并保存当前编辑内容，新增与修改由标识/版本等条件区分。
   */
  public String save(User actor, String id, Edit edit, String request) {
    admin(actor);
    var preset = PRESETS.stream()
      .filter(p -> p.provider().equals(edit.provider()))
      .findFirst()
      .orElseThrow(() -> new ApiException(400, "BAD_MAIL_PROVIDER", "请选择支持的邮箱服务商"));
    String email = AuthService.normalizeEmail(edit.email());
    if (
      !preset.domains().isEmpty() &&
      preset
        .domains()
        .stream()
        .noneMatch(domain -> email.endsWith("@" + domain))
    ) throw new ApiException(
      400,
      "BAD_MAIL_PROVIDER",
      "邮箱地址与服务商不匹配，请选择对应服务商或其他 SMTP"
    );
    boolean custom = preset.provider().equals("CUSTOM");
    var settings = new SmtpTransportFactory.Settings(
      custom ? Objects.toString(edit.host(), "").trim().toLowerCase(Locale.ROOT) : preset.host(),
      custom ? (edit.port() == null ? 465 : edit.port()) : preset.port(),
      email,
      custom ? Objects.toString(edit.security(), "SSL") : preset.security()
    );
    if (custom) transport.validate(settings);
    var before = id == null ? null : row(id, false);
    if (before != null) revision(before, edit.revision());
    String target = id == null ? UUID.randomUUID().toString() : id;
    String code = Objects.toString(edit.authorizationCode(), "").trim();
    if (code.chars().anyMatch(Character::isISOControl)) throw new ApiException(
      400,
      "BAD_MAIL_SECRET",
      "授权码格式无效"
    );
    if (
      code.isBlank() &&
      (before == null ||
        !settings.equals(settings(before)) ||
        !edit.provider().equals(before.get("provider")))
    ) throw new ApiException(
      400,
      "MAIL_SECRET_REQUIRED",
      "新增邮箱或变更邮箱/SMTP 地址时必须输入对应授权码"
    );
    String encrypted = code.isBlank()
      ? (String) before.get("secret_cipher")
      : encrypt(code, target);
    var selected = selection();
    boolean active = id != null && id.equals(selected.get("profile_id"));
    if (active) check(settings, code.isBlank() ? decrypt(before) : code);
    tx.executeWithoutResult(status -> {
      var current = lock();
      if (before != null) {
        var latest = row(id, true);
        revision(latest, edit.revision());
        if (id.equals(current.get("profile_id")) && !active) throw new ApiException(
          409,
          "MAIL_PROFILE_CHANGED",
          "配置刚被启用，请刷新并重新保存"
        );
      }
      if (before == null) jdbc.update(
        "INSERT INTO mail_profile(id,namespace,name,provider,email,host,port,security,secret_cipher) VALUES(?,?,?,?,?,?,?,?,?)",
        target,
        namespace,
        edit.name().trim(),
        edit.provider(),
        email,
        settings.host(),
        settings.port(),
        settings.security(),
        encrypted
      );
      else jdbc.update(
        "UPDATE mail_profile SET name=?,provider=?,email=?,host=?,port=?,security=?,secret_cipher=?,revision=revision+1 WHERE id=? AND namespace=?",
        edit.name().trim(),
        edit.provider(),
        email,
        settings.host(),
        settings.port(),
        settings.security(),
        encrypted,
        id,
        namespace
      );
      audit(actor, "MAIL_PROFILE_SAVE", request);
    });
    return target;
  }

  /**
   * 切换启用配置；结合连接验证和事务逻辑理解失败时保留原项的规则。
   */
  public void activate(User actor, String id, Selection change, String request) {
    admin(actor);
    var before = row(id, false);
    revision(before, change.revision());
    if (change.enabled()) check(settings(before), decrypt(before));
    tx.executeWithoutResult(status -> {
      lock();
      revision(row(id, true), change.revision());
      if (change.enabled()) jdbc.update(
        "UPDATE mail_selection SET mode='DATABASE',profile_id=? WHERE namespace=?",
        id,
        namespace
      );
      else jdbc.update(
        "UPDATE mail_selection SET mode='DISABLED',profile_id=NULL WHERE namespace=? AND profile_id=?",
        namespace,
        id
      );
      audit(actor, change.enabled() ? "MAIL_PROFILE_ACTIVATE" : "MAIL_PROFILE_DISABLE", request);
    });
  }

  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  public void delete(User actor, String id, Long expected, String request) {
    admin(actor);
    tx.executeWithoutResult(status -> {
      var selected = lock();
      revision(row(id, true), expected);
      if (id.equals(selected.get("profile_id"))) throw new ApiException(
        409,
        "MAIL_PROFILE_ACTIVE",
        "请先切换或停用当前邮箱，再删除配置"
      );
      jdbc.update("DELETE FROM mail_profile WHERE namespace=? AND id=?", namespace, id);
      audit(actor, "MAIL_PROFILE_DELETE", request);
    });
  }

  /**
   * 测试已保存连接配置，结果不等于真实业务请求已经完成。
   */
  public Map<String, Object> test(User actor, String id, Long expected, String request) {
    admin(actor);
    var row = row(id, false);
    revision(row, expected);
    check(settings(row), decrypt(row));
    audit(actor, "MAIL_PROFILE_TEST", request);
    return Map.of("ok", true, "message", "SMTP 连接与认证成功，未发送邮件");
  }

  /**
   * 选择实际发送所需的连接参数与凭据，环境模式和数据库模式走不同分支。
   */
  public Delivery delivery() {
    var rows = jdbc.queryForList(
      "SELECT s.mode,p.* FROM mail_selection s LEFT JOIN mail_profile p ON p.id=s.profile_id AND p.namespace=s.namespace WHERE s.namespace=?",
      namespace
    );
    if (rows.isEmpty() || "ENV".equals(rows.get(0).get("mode"))) return null;
    var row = rows.get(0);
    if (!"DATABASE".equals(row.get("mode")) || row.get("id") == null) throw new ApiException(
      503,
      "MAIL_DISABLED",
      "验证码邮件发送暂未启用"
    );
    return new Delivery(settings(row), decrypt(row));
  }

  /**
   * 将已有环境配置导入数据库配置管理，避免重复启动反复创建。
   */
  public void importEnvironment(
    SmtpTransportFactory.Settings settings,
    String code,
    String provider
  ) {
    if (!cipher.ready()) return;
    tx.executeWithoutResult(status -> {
      var selected = lock();
      if (
        !"ENV".equals(selected.get("mode")) ||
        jdbc.queryForObject(
          "SELECT COUNT(*) FROM mail_profile WHERE namespace=?",
          Integer.class,
          namespace
        ) > 0
      ) return;
      String id = UUID.randomUUID().toString();
      jdbc.update(
        "INSERT INTO mail_profile(id,namespace,name,provider,email,host,port,security,secret_cipher) VALUES(?,?,?,?,?,?,?,?,?)",
        id,
        namespace,
        "原发件邮箱",
        provider,
        settings.email(),
        settings.host(),
        settings.port(),
        settings.security(),
        encrypt(code, id)
      );
      jdbc.update(
        "UPDATE mail_selection SET mode='DATABASE',profile_id=? WHERE namespace=?",
        id,
        namespace
      );
      jdbc.update(
        "INSERT INTO audit_log(action,request_id) VALUES('MAIL_ENV_IMPORT',?)",
        "mail-bootstrap:" + AuthService.hash(namespace).substring(0, 16)
      );
    });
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
