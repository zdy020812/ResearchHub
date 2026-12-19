package com.researchhub.community;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.web.bind.annotation.*;

/**
 * 成员打卡与管理员时间线的 HTTP 入口。本人查看和管理员查看采用不同服务方法；写入请求包含幂等标识、预期状态版本和单次定位授权。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
public class AttendanceController {

  private final AttendanceService attendance;
  private final AuthService auth;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public AttendanceController(AttendanceService attendance, AuthService auth) {
    this.attendance = attendance;
    this.auth = auth;
  }

  @GetMapping("/api/attendance/me")
  /**
   * 读取当前成员本人名下的记录，身份来自服务端认证。
   */
  public Map<String, Object> mine(
    HttpServletRequest request,
    @RequestParam(required = false) String date,
    @RequestParam(defaultValue = "") String before,
    @RequestParam(defaultValue = "20") int size
  ) {
    return attendance.mine(auth.current(request), date, before, size);
  }

  @PostMapping({ "/api/attendance/punch", "/api/checkins" })
  /**
   * 在事务中检查幂等键、状态版本及当前时段，再记录签到/签退与定位事件。
   */
  public Map<String, Object> punch(
    HttpServletRequest request,
    @RequestBody AttendanceService.Punch body,
    @RequestHeader(value = "Idempotency-Key", required = false) String key
  ) {
    return attendance.punch(
      auth.current(request),
      body,
      key,
      Objects.toString(request.getAttribute("requestId"), "")
    );
  }

  @GetMapping("/api/admin/attendance")
  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Map<String, Object> list(
    HttpServletRequest request,
    @RequestParam(required = false) String date,
    @RequestParam(defaultValue = "") String search,
    @RequestParam(defaultValue = "1") int page,
    @RequestParam(defaultValue = "20") int size
  ) {
    return attendance.administration(auth.admin(request), date, search.strip(), page, size);
  }

  @GetMapping("/api/admin/attendance/members/{id}")
  /**
   * 读取指定成员信息；管理员时间线与社区资料采用各自的字段边界。
   */
  public Map<String, Object> member(
    HttpServletRequest request,
    @PathVariable long id,
    @RequestParam(required = false) String date,
    @RequestParam(defaultValue = "") String before,
    @RequestParam(defaultValue = "20") int size
  ) {
    return attendance.member(auth.admin(request), id, date, before, size);
  }
}
