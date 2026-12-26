package com.researchhub.document;

import static com.researchhub.document.Documents.*;

import com.researchhub.auth.AuthService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.core.io.Resource;
import org.springframework.http.*;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * 资料库 HTTP 入口。把私人资料、公共资料与管理员导入等请求交给 DocumentService；文件响应依然经过服务端权限判断，前端传来的文档 ID 不代表访问许可。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@RestController
@Validated
public class DocumentController {

  private final DocumentService documents;
  private final DocumentStorage storage;
  private final AuthService auth;
  private final DocumentCache cache;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public DocumentController(
    DocumentService documents,
    DocumentStorage storage,
    AuthService auth,
    DocumentCache cache
  ) {
    this.documents = documents;
    this.storage = storage;
    this.auth = auth;
    this.cache = cache;
  }

  @GetMapping("/api/documents")
  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Page list(
    HttpServletRequest r,
    @RequestParam(defaultValue = "private") String scope,
    @RequestParam(defaultValue = "") @Size(max = 100) String search,
    @RequestParam(defaultValue = "") @Size(max = 30) String tag,
    @RequestParam(defaultValue = "false") boolean favorites,
    @RequestParam(defaultValue = "1") int page,
    @RequestParam(defaultValue = "12") int size
  ) {
    return documents.list(auth.current(r), scope, search.trim(), tag.trim(), favorites, page, size);
  }

  @GetMapping("/api/admin/documents")
  /**
   * 查询当前可访问的公共资料分页。
   */
  public Page publicList(
    HttpServletRequest r,
    @RequestParam(defaultValue = "") @Size(max = 100) String search,
    @RequestParam(defaultValue = "") @Size(max = 30) String tag,
    @RequestParam(defaultValue = "false") boolean favorites,
    @RequestParam(defaultValue = "1") int page,
    @RequestParam(defaultValue = "12") int size
  ) {
    return documents.list(auth.admin(r), "admin", search, tag, favorites, page, size);
  }

  @GetMapping("/api/documents/tags")
  /**
   * 读取或规范化当前可用标签；查看参数类型区分查询、请求清洗与 JSON 转换。
   */
  public List<String> tags(
    HttpServletRequest r,
    @RequestParam(defaultValue = "private") String scope
  ) {
    return documents.tags(auth.current(r), scope);
  }

  @GetMapping("/api/admin/documents/tags")
  /**
   * 查询当前可访问的公共资料标签。
   */
  public List<String> publicTags(HttpServletRequest r) {
    return documents.tags(auth.admin(r), "admin");
  }

  @PostMapping(value = "/api/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  /**
   * 处理 multipart 上传，校验文件并把业务记录与存储结果关联。
   */
  public View upload(
    HttpServletRequest r,
    @RequestPart("file") MultipartFile file,
    @Valid @RequestPart("metadata") Edit metadata
  ) {
    return documents.upload(
      auth.current(r),
      "PRIVATE",
      metadata,
      file,
      String.valueOf(r.getAttribute("requestId"))
    );
  }

  @PostMapping(value = "/api/admin/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  /**
   * 管理员上传公共资料，公共资料的管理权限与私人文档所有权分开。
   */
  public View importPublic(
    HttpServletRequest r,
    @RequestPart("file") MultipartFile file,
    @Valid @RequestPart("metadata") Edit metadata
  ) {
    return documents.upload(
      auth.admin(r),
      "PUBLIC",
      metadata,
      file,
      String.valueOf(r.getAttribute("requestId"))
    );
  }

  /** 管理员选择公共文档的授权成员，不向普通用户公开邮箱或全部名单。 */
  @GetMapping("/api/admin/documents/members")
  public List<MemberOption> audienceMembers(HttpServletRequest r) {
    return documents.audienceMembers(auth.admin(r));
  }

  /** 独立更新已上传公共文档的可见范围，无需重新上传或建立索引。 */
  @PatchMapping("/api/admin/documents/{id}/audience")
  public Map<String, String> audience(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestBody Audience audience
  ) {
    documents.editAudience(
      auth.admin(r),
      id,
      audience,
      String.valueOf(r.getAttribute("requestId"))
    );
    return Map.of("message", "文档可见范围已更新");
  }

  @GetMapping("/api/documents/{id}")
  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  public View detail(HttpServletRequest r, @PathVariable long id) {
    return documents.detail(auth.current(r), id);
  }

  @PutMapping("/api/documents/{id}")
  /**
   * 更新已有记录，注意版本检查、权限及后续缓存/投影刷新。
   */
  public Map<String, String> edit(
    HttpServletRequest r,
    @PathVariable long id,
    @Valid @RequestBody Edit metadata
  ) {
    documents.edit(auth.current(r), id, metadata, String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "文档信息已更新");
  }

  @DeleteMapping("/api/documents/{id}")
  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  public Map<String, String> delete(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam @Min(1) long revision
  ) {
    documents.delete(auth.current(r), id, revision, String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "文档已删除");
  }

  @DeleteMapping("/api/admin/documents/{id}")
  /**
   * 撤回公共资料发布状态，后续原文件与旧索引访问也须重新检查。
   */
  public Map<String, String> unpublish(
    HttpServletRequest r,
    @PathVariable long id,
    @RequestParam @Min(1) long revision
  ) {
    documents.published(
      auth.admin(r),
      id,
      new Status(false, revision),
      String.valueOf(r.getAttribute("requestId"))
    );
    return Map.of("message", "公共文档已下架");
  }

  @PatchMapping("/api/admin/documents/{id}/status")
  /**
   * 更新账号启停/文档发布状态；只写入该接口允许修改的状态字段。
   */
  public Map<String, String> status(
    HttpServletRequest r,
    @PathVariable long id,
    @Valid @RequestBody Status status
  ) {
    documents.published(auth.admin(r), id, status, String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "发布状态已更新");
  }

  @PutMapping("/api/documents/{id}/favorite")
  /**
   * 读取、设置或取消收藏关系，具体操作由参数决定。
   */
  public Map<String, String> favorite(HttpServletRequest r, @PathVariable long id) {
    documents.favorite(auth.current(r), id, true);
    return Map.of("message", "已收藏");
  }

  @DeleteMapping("/api/documents/{id}/favorite")
  /**
   * 取消收藏关系。
   */
  public Map<String, String> unfavorite(HttpServletRequest r, @PathVariable long id) {
    documents.favorite(auth.current(r), id, false);
    return Map.of("message", "已取消收藏");
  }

  @GetMapping({ "/api/documents/{id}/content", "/api/documents/{id}/download" })
  /**
   * 权限检查后取得文件资源/文件信息；文件键本身不是授权凭据。
   */
  public ResponseEntity<Resource> content(HttpServletRequest r, @PathVariable long id) {
    FileInfo file = documents.content(auth.current(r), id);
    boolean download = r.getRequestURI().endsWith("/download");
    return ResponseEntity.ok()
      .contentType(
        MediaType.parseMediaType(
          file.format().equals("PDF") ? "application/pdf" : "text/plain;charset=UTF-8"
        )
      )
      .header(
        "Content-Disposition",
        (download ? ContentDisposition.attachment() : ContentDisposition.inline())
          .filename(file.originalName(), StandardCharsets.UTF_8)
          .build()
          .toString()
      )
      .header("Content-Security-Policy", "default-src 'none'; sandbox")
      // 授权可能随后被撤销，浏览器不能直接复用历史缓存绕过下一次权限检查。
      .cacheControl(CacheControl.noStore())
      .contentLength(file.sizeBytes())
      .body(storage.resource(file.objectKey()));
  }

  @GetMapping("/api/admin/cache/documents")
  /**
   * 返回当前模块的诊断统计，供管理或性能验收使用。
   */
  public Map<String, Object> stats(HttpServletRequest r) {
    auth.admin(r);
    return cache.stats();
  }
}
