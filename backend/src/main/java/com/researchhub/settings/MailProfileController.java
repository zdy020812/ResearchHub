package com.researchhub.settings;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * 管理员验证码发件邮箱配置入口。保存多组配置、启用切换、测试和删除都交给 MailProfiles；revision 防止旧页面覆盖另一管理员的修改。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
@RequestMapping("/api/admin/mail-profiles")
public class MailProfileController {

  private final MailProfiles profiles;
  private final AuthService auth;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public MailProfileController(MailProfiles profiles, AuthService auth) {
    this.profiles = profiles;
    this.auth = auth;
  }

  /**
   * 读取过滤器写入的请求标识，用于审计串联。
   */
  private String rid(HttpServletRequest r) {
    return String.valueOf(r.getAttribute("requestId"));
  }

  public record Revision(Long revision) {}

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  @GetMapping
  public Map<String, Object> list(HttpServletRequest r) {
    auth.admin(r);
    return profiles.list();
  }

  /**
   * 创建当前模块的记录或对象，校验与写入规则见方法体。
   */
  @PostMapping
  public Map<String, String> create(
    HttpServletRequest r,
    @Valid @RequestBody MailProfiles.Edit body
  ) {
    return Map.of("id", profiles.save(auth.admin(r), null, body, rid(r)));
  }

  /**
   * 更新已有配置，保持请求版本与数据库当前版本一致。
   */
  @PutMapping("/{id}")
  public Map<String, String> update(
    HttpServletRequest r,
    @PathVariable String id,
    @Valid @RequestBody MailProfiles.Edit body
  ) {
    return Map.of("id", profiles.save(auth.admin(r), id, body, rid(r)));
  }

  /**
   * 切换启用配置；结合连接验证和事务逻辑理解失败时保留原项的规则。
   */
  @PostMapping("/{id}/activate")
  public Map<String, Boolean> activate(
    HttpServletRequest r,
    @PathVariable String id,
    @Valid @RequestBody MailProfiles.Selection body
  ) {
    profiles.activate(auth.admin(r), id, body, rid(r));
    return Map.of("ok", true);
  }

  /**
   * 测试已保存连接配置，结果不等于真实业务请求已经完成。
   */
  @PostMapping("/{id}/test")
  public Map<String, Object> test(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Revision body
  ) {
    return profiles.test(auth.admin(r), id, body.revision(), rid(r));
  }

  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  @DeleteMapping("/{id}")
  public Map<String, Boolean> delete(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestParam Long revision
  ) {
    profiles.delete(auth.admin(r), id, revision, rid(r));
    return Map.of("ok", true);
  }
}
