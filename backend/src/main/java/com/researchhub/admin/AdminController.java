package com.researchhub.admin;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.user.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.*;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/**
 * 管理员用户管理入口。使用 AuthService 确认管理员身份，再通过 UserMapper 查询或变更账号；停用账号也要撤销旧会话并使社区投影失效。角色与账号状态以服务端数据库为准。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
@RequestMapping("/api/admin/users")
public class AdminController {

  private final AuthService auth;
  private final UserMapper users;
  private final com.researchhub.community.CommunityProjection community;

  public record Member(
    Long id,
    String email,
    String nickname,
    String avatar,
    String role,
    String status
  ) {}

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AdminController(
    AuthService auth,
    UserMapper users,
    com.researchhub.community.CommunityProjection community
  ) {
    this.auth = auth;
    this.users = users;
    this.community = community;
  }

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  @GetMapping
  public Map<String, Object> list(
    HttpServletRequest r,
    @RequestParam(defaultValue = "1") int page,
    @RequestParam(defaultValue = "10") int size
  ) {
    auth.admin(r);
    page = Math.max(1, page);
    size = Math.min(50, Math.max(1, size));
    long total = users.selectCount(null);
    List<User> rows = users.selectList(
      new QueryWrapper<User>()
        .orderByDesc("id")
        .last("LIMIT " + size + " OFFSET " + (long) (page - 1) * size)
    );
    return Map.of(
      "total",
      total,
      "page",
      page,
      "size",
      size,
      "items",
      rows
        .stream()
        .map(u ->
          new Member(
            u.id,
            u.email,
            u.nickname,
            u.avatar,
            u.role == 1 ? "ADMIN" : "USER",
            u.status == 1 ? "ENABLED" : "DISABLED"
          )
        )
        .toList()
    );
  }

  public record StatusBody(@NotNull Boolean enabled) {}

  @PatchMapping("/{id}/status")
  /**
   * 更新账号启停/文档发布状态；只写入该接口允许修改的状态字段。
   */
  @Transactional
  public Map<String, String> status(
    @PathVariable Long id,
    @Valid @RequestBody StatusBody body,
    HttpServletRequest r
  ) {
    User actor = auth.admin(r);
    User target = users.selectOne(new QueryWrapper<User>().eq("id", id).last("FOR UPDATE"));
    if (target == null) throw new ApiException(404, "NOT_FOUND", "用户不存在");
    if (target.role == 1) throw new ApiException(403, "FORBIDDEN", "管理员状态不能通过此接口修改");
    int status = body.enabled ? 1 : 0;
    if (target.status != status) {
      target.status = status;
      target.authVersion++;
      users.updateById(target);
      community.membershipChanged();
      auth.audit(
        actor.id,
        status == 1 ? "USER_ENABLE" : "USER_DISABLE",
        id,
        String.valueOf(r.getAttribute("requestId"))
      );
      if (status == 0) auth.revoke(id);
    }
    return Map.of("message", "操作成功");
  }
}
