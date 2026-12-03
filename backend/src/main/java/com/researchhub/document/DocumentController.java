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

@RestController
@Validated
public class DocumentController {
  private final DocumentService documents;
  private final DocumentStorage storage;
  private final AuthService auth;
  private final DocumentCache cache;

  public DocumentController(
      DocumentService documents, DocumentStorage storage, AuthService auth, DocumentCache cache) {
    this.documents = documents;
    this.storage = storage;
    this.auth = auth;
    this.cache = cache;
  }

  @GetMapping("/api/documents")
  public Page list(
      HttpServletRequest r,
      @RequestParam(defaultValue = "private") String scope,
      @RequestParam(defaultValue = "") @Size(max = 100) String search,
      @RequestParam(defaultValue = "") @Size(max = 30) String tag,
      @RequestParam(defaultValue = "false") boolean favorites,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "12") int size) {
    return documents.list(auth.current(r), scope, search.trim(), tag.trim(), favorites, page, size);
  }

  @GetMapping("/api/admin/documents")
  public Page publicList(
      HttpServletRequest r,
      @RequestParam(defaultValue = "") @Size(max = 100) String search,
      @RequestParam(defaultValue = "") @Size(max = 30) String tag,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "12") int size) {
    return documents.list(auth.admin(r), "admin", search, tag, false, page, size);
  }

  @GetMapping("/api/documents/tags")
  public List<String> tags(
      HttpServletRequest r, @RequestParam(defaultValue = "private") String scope) {
    return documents.tags(auth.current(r), scope);
  }

  @GetMapping("/api/admin/documents/tags")
  public List<String> publicTags(HttpServletRequest r) {
    return documents.tags(auth.admin(r), "admin");
  }

  @PostMapping(value = "/api/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  public View upload(
      HttpServletRequest r,
      @RequestPart("file") MultipartFile file,
      @Valid @RequestPart("metadata") Edit metadata) {
    return documents.upload(
        auth.current(r), "PRIVATE", metadata, file, String.valueOf(r.getAttribute("requestId")));
  }

  @PostMapping(value = "/api/admin/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  @ResponseStatus(HttpStatus.CREATED)
  public View importPublic(
      HttpServletRequest r,
      @RequestPart("file") MultipartFile file,
      @Valid @RequestPart("metadata") Edit metadata) {
    return documents.upload(
        auth.admin(r), "PUBLIC", metadata, file, String.valueOf(r.getAttribute("requestId")));
  }

  @GetMapping("/api/documents/{id}")
  public View detail(HttpServletRequest r, @PathVariable long id) {
    return documents.detail(auth.current(r), id);
  }

  @PutMapping("/api/documents/{id}")
  public Map<String, String> edit(
      HttpServletRequest r, @PathVariable long id, @Valid @RequestBody Edit metadata) {
    documents.edit(auth.current(r), id, metadata, String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "文档信息已更新");
  }

  @DeleteMapping("/api/documents/{id}")
  public Map<String, String> delete(
      HttpServletRequest r, @PathVariable long id, @RequestParam @Min(1) long revision) {
    documents.delete(auth.current(r), id, revision, String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "文档已删除");
  }

  @DeleteMapping("/api/admin/documents/{id}")
  public Map<String, String> unpublish(
      HttpServletRequest r, @PathVariable long id, @RequestParam @Min(1) long revision) {
    documents.published(
        auth.admin(r),
        id,
        new Status(false, revision),
        String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "公共文档已下架");
  }

  @PatchMapping("/api/admin/documents/{id}/status")
  public Map<String, String> status(
      HttpServletRequest r, @PathVariable long id, @Valid @RequestBody Status status) {
    documents.published(auth.admin(r), id, status, String.valueOf(r.getAttribute("requestId")));
    return Map.of("message", "发布状态已更新");
  }

  @PutMapping("/api/documents/{id}/favorite")
  public Map<String, String> favorite(HttpServletRequest r, @PathVariable long id) {
    documents.favorite(auth.current(r), id, true);
    return Map.of("message", "已收藏");
  }

  @DeleteMapping("/api/documents/{id}/favorite")
  public Map<String, String> unfavorite(HttpServletRequest r, @PathVariable long id) {
    documents.favorite(auth.current(r), id, false);
    return Map.of("message", "已取消收藏");
  }

  @GetMapping({"/api/documents/{id}/content", "/api/documents/{id}/download"})
  public ResponseEntity<Resource> content(HttpServletRequest r, @PathVariable long id) {
    FileInfo file = documents.content(auth.current(r), id);
    boolean download = r.getRequestURI().endsWith("/download");
    return ResponseEntity.ok()
        .contentType(
            MediaType.parseMediaType(
                file.format().equals("PDF") ? "application/pdf" : "text/plain;charset=UTF-8"))
        .header(
            "Content-Disposition",
            (download ? ContentDisposition.attachment() : ContentDisposition.inline())
                .filename(file.originalName(), StandardCharsets.UTF_8)
                .build()
                .toString())
        .header("Content-Security-Policy", "default-src 'none'; sandbox")
        .contentLength(file.sizeBytes())
        .body(storage.resource(file.objectKey()));
  }

  @GetMapping("/api/admin/cache/documents")
  public Map<String, Object> stats(HttpServletRequest r) {
    auth.admin(r);
    return cache.stats();
  }
}
