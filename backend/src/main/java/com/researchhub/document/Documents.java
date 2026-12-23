package com.researchhub.document;

import jakarta.validation.constraints.*;
import java.util.List;

/**
 * 文档模块共享的数据结构集合。record 是不可变的数据载体：Access 用于权限事实，Metadata 用于展示元数据，Edit/Status 用于请求，FileInfo 用于文件位置；集合本身不负责数据库操作。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
public final class Documents {

  /**
   * 构造器：初始化此对象或限制工具类实例化；这里不是HTTP接口，也不是数据库查询。
   */
  private Documents() {}

  // 访问事实快照：所有者、可见范围、状态和版本共同决定读取/编辑权限。
  public record Access(
    long id,
    long ownerId,
    String visibility,
    String status,
    long revision,
    boolean publicAllowed
  ) {}

  // 仅缓存元数据；object_key 不进入缓存、接口或日志。
  // 展示元数据，不包含原文件正文。
  public record Metadata(
    long id,
    long ownerId,
    String visibility,
    String status,
    String title,
    String authors,
    Integer publicationYear,
    String description,
    List<String> tags,
    long revision,
    String createdAt,
    String updatedAt,
    String originalName,
    String format,
    long sizeBytes,
    Integer pageCount,
    String indexStatus
  ) {
    public Metadata withIndexStatus(String value) {
      return new Metadata(
        id,
        ownerId,
        visibility,
        status,
        title,
        authors,
        publicationYear,
        description,
        tags,
        revision,
        createdAt,
        updatedAt,
        originalName,
        format,
        sizeBytes,
        pageCount,
        value
      );
    }
  }

  // 公共文档授权范围及独立修订号。成员编号只对管理员返回。
  public record Audience(String scope, List<Long> memberIds, long revision) {}

  // 授权表单显示的成员选项，包含账号状态以便管理历史授权。
  public record MemberOption(long id, String nickname, String email, boolean enabled) {}

  // 页面视图：把展示数据与当前用户相关的收藏、可编辑状态及授权范围组合。
  public record View(Metadata document, boolean favorite, boolean canEdit, Audience audience) {}

  // 编辑请求：字段约束由Bean Validation与服务层共同检查，revision用来检测旧页面覆盖。
  public record Edit(
    @NotBlank @Size(max = 200) String title,
    @Size(max = 300) String authors,
    @Min(1000) @Max(2200) Integer publicationYear,
    @Size(max = 2000) String description,
    @Size(max = 12) List<@NotBlank @Size(max = 30) String> tags,
    @Min(1) long revision,
    Audience audience
  ) {
    // 兼容已有私人上传和历史调用方；未指定范围的公共上传保持原有全体公开语义。
    public Edit(
      String title,
      String authors,
      Integer publicationYear,
      String description,
      List<String> tags,
      long revision
    ) {
      this(title, authors, publicationYear, description, tags, revision, null);
    }
  }

  // 状态变更请求，携带期望版本，防止并发修改被覆盖。
  public record Status(@NotNull Boolean published, @Min(1) long revision) {}

  // 分页结果：当前页列表与总数分开，列表长度不等于全部记录数。
  public record Page(List<View> items, long total, int page, int size) {}

  // 原文件描述与存储信息；存储键交由Storage解释，不直接当任意磁盘路径使用。
  public record FileInfo(
    String objectKey,
    String originalName,
    String format,
    long sizeBytes,
    Integer pageCount
  ) {}
}
