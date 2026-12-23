package com.researchhub.community;

import com.researchhub.common.ApiException;
import com.researchhub.common.ImageNormalizer;
import com.researchhub.user.User;
import java.io.*;
import java.nio.file.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.*;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/**
 * 社区附件文件处理。校验 PNG/JPEG 和体积、解码并归一化后写磁盘，SQL 记录上传者与笔记归属。每次取图片仍检查可见范围，未关联附件按期限清理。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Service
public class CommunityImages {

  final CommunityService community;
  final Path root;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public CommunityImages(
    CommunityService community,
    @Value("${app.community-storage-root:../.data/community}") String root
  ) {
    this.community = community;
    this.root = Path.of(root).toAbsolutePath().normalize();
  }

  /**
   * 构造当前图片内容或格式不合法的业务异常。
   */
  ApiException invalid() {
    return new ApiException(400, "BAD_COMMUNITY_IMAGE", "请上传10MB以内可解码的 PNG 或 JPEG 图片");
  }

  /**
   * 处理 multipart 上传，校验文件并把业务记录与存储结果关联。
   */
  public Map<String, String> upload(User user, MultipartFile file) {
    byte[] normalized = ImageNormalizer.normalize(file, this::invalid);
    String id = UUID.randomUUID().toString();
    Path target = root.resolve(id + ".png");
    try {
      Files.createDirectories(root);
      Files.write(target, normalized, StandardOpenOption.CREATE_NEW);
      community.tx.executeWithoutResult(s -> {
        community.actor(user);
        community.db.update(
          "INSERT INTO community_image(id,namespace,owner_id,created_at) VALUES(?,?,?,?)",
          id,
          community.ns,
          user.id,
          community.now()
        );
      });
    } catch (Exception e) {
      try {
        Files.deleteIfExists(target);
      } catch (IOException ignored) {}
      if (e instanceof ApiException a) throw a;
      throw new ApiException(503, "IMAGE_STORAGE_UNAVAILABLE", "图片保存暂时失败，请重试");
    }
    return Map.of("url", "/api/community/images/" + id);
  }

  /**
   * 核对图片记录和当前笔记权限，再返回受控存储目录中的资源。
   */
  public Resource content(User user, String id) {
    if (!id.matches("[a-f0-9-]{36}")) throw community.missing();
    var rows = community.db.queryForList(
      "SELECT owner_id,post_id,comment_id FROM community_image WHERE namespace=? AND id=?",
      community.ns,
      id
    );
    if (rows.isEmpty()) throw community.missing();
    var image = rows.get(0);
    if (image.get("comment_id") != null) {
      // 评论图片继承评论作者和公开笔记的可见权限，删除/撤回后旧图片链接也会失效。
      var comments = community.db.queryForList(
        "SELECT c.post_id FROM community_comment c JOIN app_user u ON u.id=c.author_id AND u.status=1 WHERE c.namespace=? AND c.id=? AND c.deleted=FALSE",
        community.ns,
        image.get("comment_id")
      );
      if (
        comments.isEmpty() ||
        !community.publicRow(
          community.readable(user, ((Number) comments.get(0).get("post_id")).longValue())
        )
      ) throw community.missing();
    } else if (image.get("post_id") == null) {
      if (((Number) image.get("owner_id")).longValue() != user.id) throw community.missing();
    } else community.readable(user, ((Number) image.get("post_id")).longValue());
    Path path = root.resolve(id + ".png");
    if (!Files.isRegularFile(path)) throw community.missing();
    return new FileSystemResource(path);
  }

  /**
   * 清理失效/孤立的数据或文件；按当前状态再次检查，允许后台重复尝试。
   */
  public void cleanup() {
    // 未使用的上传保留一天供重试；已删除评论及其父笔记的附件可以回收。
    // 撤回或临时下架不属于删除，仍保留其图片以支持恢复公开。
    String removable =
      "((i.post_id IS NULL AND i.comment_id IS NULL AND i.created_at<?) OR " +
      "(i.comment_id IS NOT NULL AND EXISTS (SELECT 1 FROM community_comment c JOIN community_post p ON p.id=c.post_id AND p.namespace=c.namespace WHERE c.id=i.comment_id AND c.namespace=i.namespace AND (c.deleted=TRUE OR p.deleted=TRUE))))";
    var cutoff = java.sql.Timestamp.from(community.clock.now().minus(1, ChronoUnit.DAYS));
    for (var row : community.db.queryForList(
      "SELECT i.id FROM community_image i WHERE i.namespace=? AND " + removable + " LIMIT 50",
      community.ns,
      cutoff
    )) {
      String id = row.get("id").toString();
      community.tx.executeWithoutResult(s -> {
        var current = community.db.queryForList(
          "SELECT i.id FROM community_image i WHERE i.namespace=? AND i.id=? AND " +
            removable +
            " FOR UPDATE",
          community.ns,
          id,
          cutoff
        );
        if (current.isEmpty()) return;
        try {
          Files.deleteIfExists(root.resolve(id + ".png"));
          community.db.update(
            "DELETE FROM community_image WHERE namespace=? AND id=?",
            community.ns,
            id
          );
        } catch (IOException ignored) {}
      });
    }
  }
}
