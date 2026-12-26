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

  /** 批量删除当前用户自己可见的聊天记录。 */
  @PostMapping("/conversations/{id}/delete-messages")
  public Object hideMessages(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody ImService.Selection body
  ) {
    service.hideMessages(auth.current(r), id, body);
    return Map.of("ok", true);
  }

  @GetMapping("/conversations/{id}/hidden-messages")
  public Object hiddenMessages(HttpServletRequest r, @PathVariable long id) {
    return service.hiddenMessages(auth.current(r), id);
  }

  /** 撤回原消息，由服务端校验发送者和两分钟有效期。 */
  @PostMapping("/conversations/{id}/messages/{message}/recall")
  public Object recall(HttpServletRequest r, @PathVariable long id, @PathVariable long message) {
    return service.recall(auth.current(r), id, message);
  }

  /** 仅在发送者点击重新编辑时读取原文字，避免撤回内容进入常规消息缓存。 */
  @GetMapping("/conversations/{id}/messages/{message}/reedit")
  public ResponseEntity<Map<String, Object>> recalledText(
    HttpServletRequest r,
    @PathVariable long id,
    @PathVariable long message
  ) {
    return ResponseEntity.ok()
      .cacheControl(CacheControl.noStore())
      .body(service.recalledText(auth.current(r), id, message));
  }

  /** 通知只触发刷新，具体删除及撤回编号由授权接口提供。 */
  @GetMapping("/conversations/{id}/message-changes")
  public Object messageChanges(HttpServletRequest r, @PathVariable long id) {
    return service.messageChanges(auth.current(r), id);
  }

  /** 转发请求由服务端重新检查原会话、目标会话及每一条消息的可见性。 */
  @PostMapping("/conversations/{id}/forward")
  public Object forward(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody ImService.Forward body
  ) {
    return service.forward(auth.current(r), id, body);
  }

  /** 合并记录详情不在普通消息列表重复下载，点击卡片时按目标会话鉴权读取。 */
  @GetMapping("/merged-messages/{message}")
  public Object mergedDetail(HttpServletRequest r, @PathVariable long message) {
    return service.mergedDetail(auth.current(r), message);
  }

  /** 合并图片使用卡片编号及条目位置访问，沿用普通聊天图片的无缓存响应。 */
  @GetMapping("/merged-messages/{message}/images/{position}")
  public ResponseEntity<Resource> mergedImage(
    HttpServletRequest r,
    @PathVariable long message,
    @PathVariable int position
  ) {
    return ResponseEntity.ok()
      .contentType(MediaType.IMAGE_PNG)
      .cacheControl(CacheControl.noStore())
      .header("X-Content-Type-Options", "nosniff")
      .body(images.mergedContent(auth.current(r), message, position));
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
    return service.shareOptions(auth.current(r), kind, q);
  }

  /** 接收 multipart 图片与客户端消息键，完成文件归一化后写入私聊消息。 */
  @PostMapping(value = "/conversations/{id}/images", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public Object image(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam String clientKey,
    @RequestParam(required = false) Long quoteId,
    @RequestPart("file") MultipartFile file
  ) {
    return images.send(auth.current(r), id, clientKey, file, quoteId);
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

  @PostMapping("/conversations/{id}/recordings/{upload}/{part}")
  public Object uploadRecording(HttpServletRequest r, @PathVariable long id,
    @PathVariable java.util.UUID upload, @PathVariable int part,
    @RequestParam(defaultValue = "") String format, @RequestPart("file") MultipartFile file)
    throws java.io.IOException {
    if (file.getSize() > 2097152) throw service.bad("录制分片过大");
    service.recordingPart(auth.current(r), id, upload, part, file.getBytes(), format);
    return java.util.Map.of("ok", true);
  }

  @GetMapping("/recordings/{message}")
  public void recording(HttpServletRequest r, @PathVariable long message,
    jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {
    response.setContentType("application/octet-stream");
    response.setHeader("Cache-Control", "no-store");
    response.setHeader("Content-Disposition", "attachment");
    service.downloadRecording(auth.current(r), message, response.getOutputStream());
  }
}
