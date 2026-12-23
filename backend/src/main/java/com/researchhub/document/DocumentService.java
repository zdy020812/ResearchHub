package com.researchhub.document;

import static com.researchhub.document.Documents.*;

import com.researchhub.common.ApiException;
import com.researchhub.user.User;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import org.springframework.web.multipart.MultipartFile;

/**
 * 资料库业务层。协调权限、元数据、文件、收藏与缓存；写入事务提交后触发缓存失效，文件失败则使用事务回调补偿。建议按 upload → detail → edit/delete/published 的顺序理解文档生命周期。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class DocumentService {

  private final DocumentRepository repository;
  private final DocumentCache cache;
  private final DocumentStorage storage;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public DocumentService(
    DocumentRepository repository,
    DocumentCache cache,
    DocumentStorage storage
  ) {
    this.repository = repository;
    this.cache = cache;
    this.storage = storage;
  }

  /**
   * 根据私人资料作者或公共资料管理员规则判断能否编辑。
   */
  public boolean canEdit(Access access, User user) {
    return access.visibility().equals("PRIVATE") ? access.ownerId() == user.id : user.role == 1;
  }

  /**
   * 读取一条记录并组装详情；注意调用链中的存在性与访问权限检查。
   */
  public View detail(User user, long id) {
    // 先取得并校验访问事实，再读展示缓存；知道文档ID不代表有权限查看元数据。
    Access access = cache.access(id, user);
    return new View(
      cache.metadata(access).withIndexStatus(repository.indexState(id, access.revision())),
      repository.favorite(user.id, id),
      canEdit(access, user),
      repository.audience(id, user.role == 1)
    );
  }

  /**
   * 查询当前模块的列表，筛选、可见范围与分页条件见参数和查询实现。
   */
  public Page list(
    User user,
    String scope,
    String search,
    String tag,
    boolean favorites,
    int page,
    int size
  ) {
    if (!Set.of("private", "public", "admin").contains(scope)) throw new ApiException(
      400,
      "BAD_SCOPE",
      "文档范围无效"
    );
    if (scope.equals("admin") && user.role != 1) throw new ApiException(
      403,
      "FORBIDDEN",
      "无管理权限"
    );
    page = Math.max(1, page);
    size = Math.min(50, Math.max(1, size));
    // 列表查询本身带用户和scope范围，不是先取所有人的资料再在前端隐藏。
    var rows = repository.list(user, scope, search, tag, favorites, page, size);
    return new Page(
      rows
        .items()
        .stream()
        .map(d ->
          new View(
            d,
            repository.favorite(user.id, d.id()),
            d.visibility().equals("PRIVATE") ? d.ownerId() == user.id : user.role == 1,
            repository.audience(d.id(), user.role == 1)
          )
        )
        .toList(),
      rows.total(),
      page,
      size
    );
  }

  /**
   * 读取或规范化当前可用标签；查看参数类型区分查询、请求清洗与 JSON 转换。
   */
  public List<String> tags(User user, String scope) {
    if (!Set.of("private", "public", "admin").contains(scope)) throw new ApiException(
      400,
      "BAD_SCOPE",
      "文档范围无效"
    );
    if (scope.equals("admin") && user.role != 1) throw new ApiException(
      403,
      "FORBIDDEN",
      "无管理权限"
    );
    return repository.allTags(user, scope);
  }

  /**
   * 规范化输入或清理历史数据，结合返回类型与调用位置理解。
   */
  private Edit clean(Edit edit) {
    List<String> tags = Optional.ofNullable(edit.tags())
      .orElse(List.of())
      .stream()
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
      edit.revision(),
      edit.audience()
    );
  }

  /**
   * 处理 multipart 上传，校验文件并把业务记录与存储结果关联。
   */
  @Transactional
  public View upload(
    User user,
    String visibility,
    Edit edit,
    MultipartFile file,
    String requestId
  ) {
    if (visibility.equals("PUBLIC") && user.role != 1) throw new ApiException(
      403,
      "FORBIDDEN",
      "无管理权限"
    );
    if ("PRIVATE".equals(visibility) && edit.audience() != null) throw new ApiException(
      400,
      "BAD_AUDIENCE",
      "私人文档不支持公共成员范围"
    );
    Audience audience = "PUBLIC".equals(visibility)
      ? checkedAudience(
          edit.audience() == null ? new Audience("ALL", List.of(), 1) : edit.audience()
        )
      : null;
    var stored = storage.store(file);
    // MySQL 回滚（包含提交时失败）时清理本次写入的唯一文件，绝不删除其他文件。
    TransactionSynchronizationManager.registerSynchronization(
      new TransactionSynchronization() {
        @Override
        public void afterCompletion(int status) {
          if (status != STATUS_COMMITTED) try {
            storage.delete(stored.file().objectKey());
          } catch (Exception ignored) {}
        }
      }
    );
    long id;
    try {
      id = repository.insert(user, visibility, clean(edit), stored.sha256(), stored.file());
    } catch (org.springframework.dao.DuplicateKeyException e) {
      throw new ApiException(409, "DUPLICATE_DOCUMENT", "当前资料库已存在相同文件，请勿重复上传");
    }
    if (audience != null) repository.initializeAudience(id, audience);
    repository.audit(
      user.id,
      visibility.equals("PUBLIC") ? "PUBLIC_DOCUMENT_IMPORT" : "DOCUMENT_UPLOAD",
      id,
      requestId
    );
    Metadata metadata = repository.metadata(id, 1);
    return new View(metadata, false, true, repository.audience(id, user.role == 1));
  }

  /** 指定范围必须有真实成员；全体公开时清空此前的授权名单。 */
  private Audience checkedAudience(Audience input) {
    if (
      input == null || !Set.of("ALL", "SELECTED").contains(Objects.toString(input.scope(), ""))
    ) throw new ApiException(400, "BAD_AUDIENCE", "请选择文档可见范围");
    if ("ALL".equals(input.scope())) return new Audience("ALL", List.of(), input.revision());
    var ids = input.memberIds();
    if (
      ids == null || ids.isEmpty() || ids.stream().anyMatch(id -> id == null || id <= 0)
    ) throw new ApiException(400, "BAD_AUDIENCE", "请至少选择一位有效成员");
    var unique = ids.stream().distinct().sorted().toList();
    if (!repository.membersExist(unique)) throw new ApiException(
      400,
      "BAD_AUDIENCE",
      "部分成员不存在，请重新选择"
    );
    return new Audience("SELECTED", unique, input.revision());
  }

  public List<MemberOption> audienceMembers(User admin) {
    if (admin.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    return repository.audienceMembers();
  }

  /**
   * 修改可见范围只更新访问策略及其修订号，原文件、收藏和已建立的索引继续有效。
   * 所有后续读取会重新查询当前权限，已撤销授权的成员无法继续读取原文或 AI 证据。
   */
  @Transactional
  public void editAudience(User admin, long id, Audience input, String requestId) {
    if (admin.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    Access access = writable(admin, id);
    if (!"PUBLIC".equals(access.visibility())) throw DocumentCache.missing();
    Audience audience = checkedAudience(input);
    if (
      audience.revision() < 1 || repository.updateAudience(id, audience) != 1
    ) throw new ApiException(409, "DOCUMENT_CHANGED", "可见范围已更新，请刷新后重试");
    repository.audit(admin.id, "DOCUMENT_AUDIENCE_EDIT", id, requestId);
  }

  /**
   * 读取并校验当前用户对目标文档的写权限。
   */
  private Access writable(User user, long id) {
    // 先取得并校验访问事实，再读展示缓存；知道文档ID不代表有权限查看元数据。
    Access access = cache.access(id, user);
    if (!canEdit(access, user)) throw new ApiException(403, "FORBIDDEN", "无权修改公共文档");
    return access;
  }

  /**
   * 标记业务状态已经变化；结合返回类型区分缓存失效与版本冲突错误。
   */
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
          } catch (Exception ignored) {}
        }
      }
    );
  }

  /**
   * 更新已有记录，注意版本检查、权限及后续缓存/投影刷新。
   */
  @Transactional
  public void edit(User user, long id, Edit edit, String requestId) {
    Access access = writable(user, id);
    if (edit.audience() != null) throw new ApiException(
      400,
      "BAD_AUDIENCE",
      "请通过可见范围设置修改授权"
    );
    if (repository.edit(id, clean(edit)) != 1) throw new ApiException(
      409,
      "DOCUMENT_CHANGED",
      "文档已更新，请刷新后编辑"
    );
    changed(id, access.revision());
    repository.audit(user.id, "DOCUMENT_EDIT", id, requestId);
  }

  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  @Transactional
  public void delete(User user, long id, long revision, String requestId) {
    Access access = writable(user, id);
    FileInfo file = repository.file(id);
    if (repository.status(id, revision, "DELETED") != 1) throw new ApiException(
      409,
      "DOCUMENT_CHANGED",
      "文档已更新，请刷新后操作"
    );
    changed(id, access.revision());
    repository.queueFileCleanup(file.objectKey());
    repository.audit(user.id, "DOCUMENT_DELETE", id, requestId);
  }

  /**
   * 更新文档/笔记的公开发布状态，并处理版本与依赖数据。
   */
  @Transactional
  public void published(User user, long id, Status status, String requestId) {
    if (user.role != 1) throw new ApiException(403, "FORBIDDEN", "无管理权限");
    Access access = writable(user, id);
    if (!access.visibility().equals("PUBLIC")) throw DocumentCache.missing();
    if (
      repository.status(id, status.revision(), status.published() ? "ACTIVE" : "UNPUBLISHED") != 1
    ) throw new ApiException(409, "DOCUMENT_CHANGED", "文档已更新，请刷新后操作");
    changed(id, access.revision());
    repository.audit(
      user.id,
      status.published() ? "DOCUMENT_PUBLISH" : "DOCUMENT_UNPUBLISH",
      id,
      requestId
    );
  }

  /**
   * 权限检查后取得文件资源/文件信息；文件键本身不是授权凭据。
   */
  public FileInfo content(User user, long id) {
    cache.access(id, user);
    return repository.file(id);
  }

  /**
   * 读取、设置或取消收藏关系，具体操作由参数决定。
   */
  @Transactional
  public void favorite(User user, long id, boolean favorite) {
    cache.access(id, user);
    repository.favorite(user.id, id, favorite);
  }
}
