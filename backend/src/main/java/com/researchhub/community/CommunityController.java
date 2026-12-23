package com.researchhub.community;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * 社区笔记、互动和管理的 HTTP 入口。取得当前成员后调用社区服务；私人草稿与公开笔记的可见范围在服务端检查，管理员入口只处理允许管理的公开内容。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
public class CommunityController {

  final CommunityService posts;
  final CommunityActivity activity;
  final CommunityImages images;
  final AuthService auth;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public CommunityController(
    CommunityService posts,
    CommunityActivity activity,
    CommunityImages images,
    AuthService auth
  ) {
    this.posts = posts;
    this.activity = activity;
    this.images = images;
    this.auth = auth;
  }

  /**
   * 读取请求标识，供社区操作审计关联。
   */
  String request(HttpServletRequest r) {
    return Objects.toString(r.getAttribute("requestId"), "");
  }

  public record Revision(long revision) {}

  /** 图片只接收已上传的内部附件编号，回复对象使用同篇笔记中的评论编号。 */
  public record Comment(String body, List<String> imageIds, Long replyToId) {}

  public record Moderation(long revision, boolean hidden, String reason) {}

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  @GetMapping("/api/posts")
  public Map<String, Object> list(
    HttpServletRequest r,
    @RequestParam(defaultValue = "latest") String mode,
    @RequestParam(defaultValue = "") String cursor,
    @RequestParam(defaultValue = "") String search,
    @RequestParam(defaultValue = "") String tag,
    @RequestParam(required = false) Long author,
    @RequestParam(defaultValue = "12") int size
  ) {
    return posts.list(auth.current(r), mode, cursor, search.strip(), tag.strip(), author, size);
  }

  /**
   * 读取当前成员关注作者的有效公开动态。
   */
  @GetMapping("/api/feed")
  public Map<String, Object> feed(
    HttpServletRequest r,
    @RequestParam(defaultValue = "") String cursor,
    @RequestParam(defaultValue = "12") int size
  ) {
    return posts.list(auth.current(r), "following", cursor, "", "", null, size);
  }

  /**
   * 创建当前模块的记录或对象，校验与写入规则见方法体。
   */
  @PostMapping("/api/posts")
  @ResponseStatus(HttpStatus.CREATED)
  public Map<String, Object> create(
    HttpServletRequest r,
    @RequestHeader(value = "Idempotency-Key", required = false) String key,
    @RequestBody CommunityService.Edit body
  ) {
    return posts.create(auth.current(r), body, key, request(r));
  }

  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  @GetMapping("/api/posts/{id}")
  public Map<String, Object> detail(HttpServletRequest r, @PathVariable long id) {
    return posts.detail(auth.current(r), id);
  }

  /**
   * 更新已有记录，注意版本检查、权限及后续缓存/投影刷新。
   */
  @PutMapping("/api/posts/{id}")
  public Map<String, Object> edit(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody CommunityService.Edit body
  ) {
    return posts.edit(auth.current(r), id, body, request(r));
  }

  /**
   * 将公开笔记撤回为私人草稿，并使依赖公开状态的投影更新。
   */
  @PostMapping("/api/posts/{id}/withdraw")
  public Map<String, String> withdraw(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody Revision body
  ) {
    posts.withdraw(auth.current(r), id, body.revision(), request(r));
    return Map.of("message", "已撤回为私密草稿");
  }

  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  @DeleteMapping("/api/posts/{id}")
  public Map<String, String> delete(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam long revision
  ) {
    posts.delete(auth.current(r), id, revision, request(r));
    return Map.of("message", "笔记已删除");
  }

  /**
   * 设置点赞关系。
   */
  @PutMapping("/api/posts/{id}/like")
  public Map<String, Object> like(HttpServletRequest r, @PathVariable long id) {
    return posts.reaction(auth.current(r), id, "LIKE", true);
  }

  /**
   * 取消点赞关系。
   */
  @DeleteMapping("/api/posts/{id}/like")
  public Map<String, Object> unlike(HttpServletRequest r, @PathVariable long id) {
    return posts.reaction(auth.current(r), id, "LIKE", false);
  }

  /**
   * 读取、设置或取消收藏关系，具体操作由参数决定。
   */
  @PutMapping("/api/posts/{id}/favorite")
  public Map<String, Object> favorite(HttpServletRequest r, @PathVariable long id) {
    return posts.reaction(auth.current(r), id, "FAVORITE", true);
  }

  /**
   * 取消收藏关系。
   */
  @DeleteMapping("/api/posts/{id}/favorite")
  public Map<String, Object> unfavorite(HttpServletRequest r, @PathVariable long id) {
    return posts.reaction(auth.current(r), id, "FAVORITE", false);
  }

  /**
   * 列出有权查看的笔记的点赞成员。
   */
  @GetMapping("/api/posts/{id}/likes")
  public List<Map<String, Object>> likers(HttpServletRequest r, @PathVariable long id) {
    return posts.likers(auth.current(r), id);
  }

  /**
   * 按游标读取有效评论，过滤不可展示的内容和账号。
   */
  @GetMapping("/api/posts/{id}/comments")
  public Map<String, Object> comments(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam(defaultValue = "0") long after,
    @RequestParam(defaultValue = "20") int size
  ) {
    return posts.comments(auth.current(r), id, after, size);
  }

  /**
   * 向仍有效的公开笔记添加评论。
   */
  @PostMapping("/api/posts/{id}/comments")
  @ResponseStatus(HttpStatus.CREATED)
  public Map<String, Object> comment(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody Comment body
  ) {
    return posts.comment(auth.current(r), id, body.body(), body.imageIds(), body.replyToId());
  }

  /**
   * 校验作者或管理权限后删除评论，并更新相关投影。
   */
  @DeleteMapping("/api/comments/{id}")
  public Map<String, String> deleteComment(HttpServletRequest r, @PathVariable long id) {
    posts.deleteComment(auth.current(r), id, request(r));
    return Map.of("message", "评论已删除");
  }

  /**
   * 读取指定成员信息；管理员时间线与社区资料采用各自的字段边界。
   */
  @GetMapping("/api/community/members/{id}")
  public Map<String, Object> member(HttpServletRequest r, @PathVariable long id) {
    return posts.profile(auth.current(r), id);
  }

  /**
   * 设置关注关系；唯一约束使重复关注不产生多条关系。
   */
  @PutMapping("/api/users/{id}/follow")
  public Map<String, Object> follow(HttpServletRequest r, @PathVariable long id) {
    return posts.follow(auth.current(r), id, true);
  }

  /**
   * 取消关注关系。
   */
  @DeleteMapping("/api/users/{id}/follow")
  public Map<String, Object> unfollow(HttpServletRequest r, @PathVariable long id) {
    return posts.follow(auth.current(r), id, false);
  }

  /**
   * 查询共同关注，返回前仍核对有效成员关系。
   */
  @GetMapping("/api/users/{id}/common-follows")
  public List<Map<String, Object>> common(HttpServletRequest r, @PathVariable long id) {
    return posts.common(auth.current(r), id);
  }

  /**
   * 读取北京时间签到日历及连续签到信息。
   */
  @GetMapping("/api/checkins")
  public Map<String, Object> calendar(
    HttpServletRequest r,
    @RequestParam(required = false) String month
  ) {
    return activity.calendar(
      auth.current(r),
      month == null ? java.time.YearMonth.from(activity.clock.today()).toString() : month
    );
  }

  /**
   * 幂等记录当前成员当天的社区访问，供活跃统计使用。
   */
  @PostMapping("/api/community/visit")
  public Map<String, String> visit(HttpServletRequest r) {
    activity.visit(auth.current(r));
    return Map.of("message", "访问已记录");
  }

  @PostMapping(value = "/api/community/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  public Map<String, String> upload(HttpServletRequest r, @RequestPart("file") MultipartFile file) {
    return images.upload(auth.current(r), file);
  }

  /**
   * 读取头像/社区图片资源，实际可见性由对应服务规则校验。
   */
  @GetMapping("/api/community/images/{id}")
  public ResponseEntity<Resource> image(HttpServletRequest r, @PathVariable String id) {
    return ResponseEntity.ok()
      .contentType(MediaType.IMAGE_PNG)
      .cacheControl(CacheControl.noStore())
      .header("X-Content-Type-Options", "nosniff")
      .body(images.content(auth.current(r), id));
  }

  /**
   * 分页读取管理范围内的记录；管理视图与私人详情分开。
   */
  @GetMapping("/api/admin/posts")
  public Map<String, Object> adminList(
    HttpServletRequest r,
    @RequestParam(defaultValue = "1") int page,
    @RequestParam(defaultValue = "15") int size
  ) {
    return posts.adminList(auth.admin(r), page, size);
  }

  /**
   * 管理员读取可管理的公开记录及处理信息。
   */
  @GetMapping("/api/admin/posts/{id}")
  public Map<String, Object> adminDetail(HttpServletRequest r, @PathVariable long id) {
    return posts.adminDetail(auth.admin(r), id);
  }

  /**
   * 记录操作者、动作和请求标识，供操作追踪；与普通调试日志用途不同。
   */
  @GetMapping("/api/admin/posts/{id}/audit")
  public List<Map<String, Object>> audit(HttpServletRequest r, @PathVariable long id) {
    return posts.auditLog(auth.admin(r), id);
  }

  /**
   * 管理员带原因下架或恢复公开笔记，并留下可回查的审计。
   */
  @PostMapping("/api/admin/posts/{id}/hide")
  public Map<String, Object> moderate(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody Moderation body
  ) {
    return posts.moderate(
      auth.admin(r),
      id,
      body.revision(),
      body.hidden(),
      body.reason(),
      request(r)
    );
  }

  /**
   * 按公开口径组合社区趋势和活跃统计，区分近似去重与精确回退。
   */
  @GetMapping("/api/admin/statistics")
  public Map<String, Object> statistics(
    HttpServletRequest r,
    @RequestParam(defaultValue = "7") int days
  ) {
    return activity.statistics(auth.admin(r), days);
  }
}
