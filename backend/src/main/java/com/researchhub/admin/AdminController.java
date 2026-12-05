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

@RestController
@RequestMapping("/api/admin/users")
public class AdminController {
  private final AuthService auth;
  private final UserMapper users;
  private final com.researchhub.community.CommunityProjection community;

  public record Member(
      Long id, String email, String nickname, String avatar, String role, String status) {}

  public AdminController(AuthService auth, UserMapper users, com.researchhub.community.CommunityProjection community) {
    this.auth = auth;
    this.users = users;
    this.community = community;
  }

  @GetMapping
  public Map<String, Object> list(
      HttpServletRequest r,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "10") int size) {
    auth.admin(r);
    page = Math.max(1, page);
    size = Math.min(50, Math.max(1, size));
    long total = users.selectCount(null);
    List<User> rows =
        users.selectList(
            new QueryWrapper<User>()
                .orderByDesc("id")
                .last("LIMIT " + size + " OFFSET " + ((long) (page - 1) * size)));
    return Map.of(
        "total",
        total,
        "page",
        page,
        "size",
        size,
        "items",
        rows.stream()
            .map(
                u ->
                    new Member(
                        u.id,
                        u.email,
                        u.nickname,
                        u.avatar,
                        u.role == 1 ? "ADMIN" : "USER",
                        u.status == 1 ? "ENABLED" : "DISABLED"))
            .toList());
  }

  public record StatusBody(@NotNull Boolean enabled) {}

  @PatchMapping("/{id}/status")
  @Transactional
  public Map<String, String> status(
      @PathVariable Long id, @Valid @RequestBody StatusBody body, HttpServletRequest r) {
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
          String.valueOf(r.getAttribute("requestId")));
      if (status == 0) auth.revoke(id);
    }
    return Map.of("message", "操作成功");
  }
}
