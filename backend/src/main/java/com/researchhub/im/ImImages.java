package com.researchhub.im;

import com.researchhub.auth.AuthService;
import com.researchhub.common.ApiException;
import com.researchhub.common.ImageNormalizer;
import com.researchhub.user.User;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.*;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

/** 聊天图片单独存放；文件地址以消息编号访问，服务端每次核对本人是否为会话成员。 */
@Service
public class ImImages {

  private final ImService im;
  private final Path root;

  public ImImages(ImService im, @Value("${app.im-storage-root}") String root) {
    this.im = im;
    this.root = Path.of(root).toAbsolutePath().normalize();
  }

  private ApiException invalid() {
    return new ApiException(400, "BAD_IM_IMAGE", "请上传 10MB 以内可解码的 PNG 或 JPEG 图片");
  }

  public Map<String, Object> send(
    User user,
    long conversation,
    String key,
    MultipartFile file,
    Long quoteId
  ) {
    im.assertParticipant(user, conversation);
    byte[] png = ImageNormalizer.normalize(file, this::invalid);
    String filename = UUID.randomUUID().toString();
    Path target = root.resolve(filename + ".png");
    // 先将归一化图片持久化，再提交消息事务；失败时回收新文件。
    try {
      Files.createDirectories(root);
      Files.write(target, png, StandardOpenOption.CREATE_NEW);
    } catch (IOException e) {
      remove(target);
      throw new ApiException(503, "IM_STORAGE_UNAVAILABLE", "聊天图片保存失败，请重试");
    }
    ImService.ImageSend result;
    try {
      result = im.sendImage(
        user,
        conversation,
        key,
        filename,
        AuthService.hash(Base64.getEncoder().encodeToString(png)),
        quoteId
      );
    } catch (RuntimeException e) {
      remove(target);
      throw e;
    }
    // 如果是同一个客户端消息键的重传，消息仍绑定第一次上传的文件，回收此次临时副本。
    // 存储键由发送事务直接返回，避免另一设备同时撤回消息导致提交后的权限查询失败。
    if (!filename.equals(result.storageKey())) remove(target);
    return result.message();
  }

  private void remove(Path path) {
    try {
      Files.deleteIfExists(path);
    } catch (IOException ignored) {}
  }

  public Resource content(User user, long message) {
    return resource(im.imageFile(user, message));
  }

  /** 合并聊天记录中的图片经过目标消息权限校验后，沿用相同的文件读取规则。 */
  public Resource mergedContent(User user, long message, int position) {
    return resource(im.mergedImageFile(user, message, position));
  }

  private Resource resource(String filename) {
    if (!filename.matches("[a-f0-9-]{36}")) throw new ApiException(
      404,
      "IM_NOT_FOUND",
      "图片不存在"
    );
    Path path = root.resolve(filename + ".png");
    if (!Files.isRegularFile(path)) throw new ApiException(404, "IM_NOT_FOUND", "图片不存在");
    return new FileSystemResource(path);
  }
}
