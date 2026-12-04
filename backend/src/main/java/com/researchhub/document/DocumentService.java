package com.researchhub.document;

import static com.researchhub.document.Documents.*;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import org.springframework.web.multipart.MultipartFile;

@Service
public class DocumentService {
  private final DocumentRepository repository;
  private final DocumentCache cache;
  private final DocumentStorage storage;

  public DocumentService(
      DocumentRepository repository, DocumentCache cache, DocumentStorage storage) {
    this.repository = repository;
    this.cache = cache;
    this.storage = storage;
  }

  public boolean canEdit(Access access, User user) {
    return access.visibility().equals("PRIVATE") ? access.ownerId() == user.id : user.role == 1;
  }

  public View detail(User user, long id) {
    Access access = cache.access(id, user);
    return new View(
        cache.metadata(access).withIndexStatus(repository.indexState(id,access.revision())), repository.favorite(user.id, id), canEdit(access, user));
  }

  public Page list(
      User user, String scope, String search, String tag, boolean favorites, int page, int size) {
    if (!Set.of("private", "public", "admin").contains(scope))
      throw new ApiException(400, "BAD_SCOPE", "文档范围无效");
    if (scope.equals("admin") && user.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    page = Math.max(1, page);
    size = Math.min(50, Math.max(1, size));
    var rows = repository.list(user, scope, search, tag, favorites, page, size);
    return new Page(
        rows.items().stream()
            .map(
                d ->
                    new View(
                        d,
                        repository.favorite(user.id, d.id()),
                        d.visibility().equals("PRIVATE") ? d.ownerId() == user.id : user.role == 1))
            .toList(),
        rows.total(),
        page,
        size);
  }

  public List<String> tags(User user, String scope) {
    if (!Set.of("private", "public", "admin").contains(scope))
      throw new ApiException(400, "BAD_SCOPE", "文档范围无效");
    if (scope.equals("admin") && user.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    return repository.allTags(user, scope);
  }

  private Edit clean(Edit edit) {
    List<String> tags =
        Optional.ofNullable(edit.tags()).orElse(List.of()).stream()
            .map(String::trim)
            .filter(v -> !v.isEmpty())
            .distinct()
            .toList();
    return new Edit(
        edit.title().trim(),
        edit.authors() == null ? "" : edit.authors().trim(),
        edit.publicationYear(),
        edit.description() == null ? "" : edit.description().trim(),
        tags,
        edit.revision());
  }

  @Transactional
  public View upload(
      User user, String visibility, Edit edit, MultipartFile file, String requestId) {
    if (visibility.equals("PUBLIC") && user.role != 1)
      throw new ApiException(403, "FORBIDDEN", "无管理权限");
    var stored = storage.store(file);
    // MySQL 回滚（包含提交时失败）时清理本次写入的唯一文件，绝不删除其他文件。
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCompletion(int status) {
            if (status != STATUS_COMMITTED)
              try {
                storage.delete(stored.file().objectKey());
              } catch (Exception ignored) {
              }
          }
        });
    long id;
    try {
      id = repository.insert(user, visibility, clean(edit), stored.sha256(), stored.file());
    } catch (org.springframework.dao.DuplicateKeyException e) {
      throw new ApiException(409, "DUPLICATE_DOCUMENT", "当前资料库已存在相同文件，请勿重复上传");
    }
    repository.audit(
        user.id,
        visibility.equals("PUBLIC") ? "PUBLIC_DOCUMENT_IMPORT" : "DOCUMENT_UPLOAD",
        id,
        requestId);
    Metadata metadata = repository.metadata(id, 1);
    return new View(metadata, false, true);
  }

  private Access writable(User user, long id) {
    Access access = cache.access(id, user);
    if (!canEdit(access, user)) throw new ApiException(403, "FORBIDDEN", "无权修改公共文档");
    return access;
  }

  private void changed(long id, long revision) {
    repository.invalidateIndex(id);
    repository.queueEviction(id, revision);
    // 删除失败保留同事务写入的重试任务；旧版本即使迟到回填也不会被新请求使用。
    TransactionSynchronizationManager.registerSynchronization(
        new TransactionSynchronization() {
          @Override
          public void afterCommit() {
            try {
              cache.evict(id, revision);
            } catch (Exception ignored) {
            }
          }
        });
  }

  @Transactional
  public void edit(User user, long id, Edit edit, String requestId) {
    Access access = writable(user, id);
    if (repository.edit(id, clean(edit)) != 1)
      throw new ApiException(409, "DOCUMENT_CHANGED", "文档已更新，请刷新后编辑");
    changed(id, access.revision());
    repository.audit(user.id, "DOCUMENT_EDIT", id, requestId);
  }

  @Transactional
  public void delete(User user, long id, long revision, String requestId) {
    Access access = writable(user, id);
    FileInfo file = repository.file(id);
    if (repository.status(id, revision, "DELETED") != 1)
      throw new ApiException(409, "DOCUMENT_CHANGED", "文档已更新，请刷新后操作");
    changed(id, access.revision());
    repository.queueFileCleanup(file.objectKey());
    repository.audit(user.id, "DOCUMENT_DELETE", id, requestId);
  }

  @Transactional
  public void published(User user, long id, Status status, String requestId) {
    if (user.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    Access access = writable(user, id);
    if (!access.visibility().equals("PUBLIC")) throw DocumentCache.missing();
    if (repository.status(id, status.revision(), status.published() ? "ACTIVE" : "UNPUBLISHED")
        != 1) throw new ApiException(409, "DOCUMENT_CHANGED", "文档已更新，请刷新后操作");
    changed(id, access.revision());
    repository.audit(
        user.id, status.published() ? "DOCUMENT_PUBLISH" : "DOCUMENT_UNPUBLISH", id, requestId);
  }

  public FileInfo content(User user, long id) {
    cache.access(id, user);
    return repository.file(id);
  }

  @Transactional
  public void favorite(User user, long id, boolean favorite) {
    cache.access(id, user);
    repository.favorite(user.id, id, favorite);
  }
}
