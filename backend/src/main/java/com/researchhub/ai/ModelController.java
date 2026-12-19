package com.researchhub.ai;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * 管理员模型配置入口。身份与字段校验后调用 ModelService，支持保存、启用、测试和删除。配置接口返回可展示的字段，完整密钥不应通过列表回显。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
@RequestMapping("/api/admin/models")
public class ModelController {

  private final ModelService models;
  private final AuthService auth;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public ModelController(ModelService models, AuthService auth) {
    this.models = models;
    this.auth = auth;
  }

  /**
   * 读取过滤器写入的请求标识，用于审计串联。
   */
  private String rid(HttpServletRequest r) {
    return String.valueOf(r.getAttribute("requestId"));
  }

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  @GetMapping
  public Map<String, Object> list(HttpServletRequest r) {
    auth.admin(r);
    return models.list();
  }

  /**
   * 创建当前模块的记录或对象，校验与写入规则见方法体。
   */
  @PostMapping
  public Map<String, String> create(
    HttpServletRequest r,
    @Valid @RequestBody ModelService.Edit edit
  ) {
    return Map.of("id", models.save(auth.admin(r), null, edit, rid(r)));
  }

  /**
   * 更新已有记录，注意版本检查、权限及后续缓存/投影刷新。
   */
  @PutMapping("/{id}")
  public Map<String, String> edit(
    HttpServletRequest r,
    @PathVariable String id,
    @Valid @RequestBody ModelService.Edit edit
  ) {
    return Map.of("id", models.save(auth.admin(r), id, edit, rid(r)));
  }

  /**
   * 切换启用配置；结合连接验证和事务逻辑理解失败时保留原项的规则。
   */
  @PostMapping("/{id}/activate")
  public Map<String, Boolean> activate(
    HttpServletRequest r,
    @PathVariable String id,
    @RequestBody Map<String, Boolean> body
  ) {
    models.activate(auth.admin(r), id, Boolean.TRUE.equals(body.get("enabled")), rid(r));
    return Map.of("ok", true);
  }

  /**
   * 管理员请求连接测试：由ModelService访问厂商的模型列表接口，返回可展示的成功/失败信息。
   */
  @PostMapping("/{id}/test")
  public Map<String, Object> test(HttpServletRequest r, @PathVariable String id) {
    auth.admin(r);
    return models.connection(id);
  }

  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  @DeleteMapping("/{id}")
  public Map<String, Boolean> delete(HttpServletRequest r, @PathVariable String id) {
    models.delete(auth.admin(r), id, rid(r));
    return Map.of("ok", true);
  }
}
