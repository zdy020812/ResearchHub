package com.researchhub.im;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.*;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/** 即时通讯 HTTP 接口。身份来自已认证的 Cookie 会话，所有写接口沿用现有 CSRF 检查。 */
@RestController
@RequestMapping("/api/im")
public class ImController {

  private final AuthService auth;
  private final ImService service;
  private final ImImages images;

  public ImController(AuthService auth, ImService service, ImImages images) {
    this.auth = auth;
    this.service = service;
    this.images = images;
  }

  /** 查询本人好友、申请及会话的汇总视图，页面切换和实时通知时统一刷新。 */
  @GetMapping("/overview")
  public Object overview(HttpServletRequest r) {
    return service.overview(auth.current(r));
  }

  /** 导航栏轻量接口，只返回未读消息数和待处理的好友申请数。 */
  @GetMapping("/badge")
  public Object badge(HttpServletRequest r) {
    return service.badge(auth.current(r));
  }

  /** 按成员昵称或编号查找已启用账号，并附带当前用户与目标成员的好友关系。 */
  @GetMapping("/members")
  public Object search(HttpServletRequest r, @RequestParam(defaultValue = "") String q) {
    return service.search(auth.current(r), q);
  }

  /** 社区成员弹窗通过此接口决定显示申请、确认或发送消息按钮。 */
  @GetMapping("/friends/{peer}")
  public Object relation(HttpServletRequest r, @PathVariable long peer) {
    return service.relation(auth.current(r), peer);
  }

  /** 发起或重新发起好友验证申请，申请者从 Cookie 对应的登录状态中取得。 */
  @PostMapping("/friends/{peer}/request")
  public Object request(
    HttpServletRequest r,
    @PathVariable long peer,
    @RequestBody ImService.FriendRequest body
  ) {
    return service.request(auth.current(r), peer, body);
  }

  /** 由申请接收者同意或拒绝，revision 防止过时的页面操作覆盖最新申请。 */
  @PostMapping("/friends/{peer}/respond")
  public Object respond(
    HttpServletRequest r,
    @PathVariable long peer,
    @RequestBody ImService.Respond body
  ) {
    return service.respond(auth.current(r), peer, body);
  }

  /** 撤回本人尚未处理的申请，或解除双方已建立的好友关系。 */
  @DeleteMapping("/friends/{peer}")
  public Object remove(HttpServletRequest r, @PathVariable long peer, @RequestParam long revision) {
    return service.remove(auth.current(r), peer, revision);
  }

  /** 查询本人可访问的私聊消息，before 翻旧记录，after 补拉断线期间的新消息。 */
  @GetMapping("/conversations/{id}/messages")
  public Object messages(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam(required = false) Long before,
    @RequestParam(required = false) Long after,
    @RequestParam(defaultValue = "") String search,
    @RequestParam(defaultValue = "50") int size
  ) {
    return service.messages(auth.current(r), id, before, after, search, size);
  }

  /** 发送文本或公开资源引用，clientKey 使同一请求的重试保持幂等。 */
  @PostMapping("/conversations/{id}/messages")
  public Object send(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody ImService.Send body
  ) {
    return service.send(auth.current(r), id, body);
  }

  /** 提交已阅读的最大消息序号，供对方展示已读回执并更新未读统计。 */
  @PostMapping("/conversations/{id}/read")
  public Object read(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody ImService.Read body
  ) {
    service.read(auth.current(r), id, body);
    return Map.of("ok", true);
  }

  /** 保存此用户自己的会话置顶与免打扰设置，对方的设置独立。 */
  @PutMapping("/conversations/{id}/preferences")
  public Object preferences(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody ImService.Preferences body
  ) {
    service.preferences(auth.current(r), id, body);
    return Map.of("ok", true);
  }

  /** 只返回当前已公开的文档与社区笔记，选中的编号仍会在发送时重新验证。 */
  @GetMapping("/share-options")
  public Object shares(
    HttpServletRequest r,
    @RequestParam String kind,
    @RequestParam(defaultValue = "") String q
  ) {
    auth.current(r);
    return service.shareOptions(kind, q);
  }

  /** 接收 multipart 图片与客户端消息键，完成文件归一化后写入私聊消息。 */
  @PostMapping(value = "/conversations/{id}/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public Object image(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam String clientKey,
    @RequestPart("file") MultipartFile file
  ) {
    return images.send(auth.current(r), id, clientKey, file);
  }

  /** 图片与消息历史采用相同的会话成员权限，禁止公开缓存。 */
  @GetMapping("/images/{message}")
  public ResponseEntity<Resource> content(HttpServletRequest r, @PathVariable long message) {
    return ResponseEntity.ok()
      .contentType(MediaType.IMAGE_PNG)
      .cacheControl(CacheControl.noStore())
      .header("X-Content-Type-Options", "nosniff")
      .body(images.content(auth.current(r), message));
  }
}
