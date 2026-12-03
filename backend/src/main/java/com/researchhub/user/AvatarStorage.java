package com.researchhub.user;

import com.researchhub.common.ApiException;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.*;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

@Component
public class AvatarStorage {
  public static final String URL_PREFIX = "/api/avatars/";
  private final Path root;

  public AvatarStorage(@Value("${app.avatar-storage-root}") String root) throws IOException {
    this.root = Path.of(root).toAbsolutePath().normalize();
    Files.createDirectories(this.root);
  }

  public String store(MultipartFile file) {
    String name =
        Optional.ofNullable(file.getOriginalFilename()).orElse("").toLowerCase(Locale.ROOT);
    if (!name.matches(".*\\.(png|jpg|jpeg)$")
        || file.isEmpty()
        || file.getSize() > 5L * 1024 * 1024)
      throw new ApiException(400, "BAD_AVATAR", "请选择不超过 5 MB 的 JPG 或 PNG 图片");
    BufferedImage source;
    // 不能信任扩展名或 Content-Type；先识别真实格式，再设置选区和采样，不按原图宽高拒绝图片。
    try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(file.getBytes()))) {
      if (input == null) throw new IOException();
      var readers = ImageIO.getImageReaders(input);
      if (!readers.hasNext()) throw new IOException();
      var reader = readers.next();
      try {
        if (!Set.of("PNG", "JPEG").contains(reader.getFormatName().toUpperCase(Locale.ROOT)))
          throw new IOException();
        reader.setInput(input, true, true);
        int width = reader.getWidth(0), height = reader.getHeight(0);
        if (width < 1 || height < 1) throw new IOException();
        // 网页只上传用户已裁剪的 512px 图片；兼容直接上传原图时，先取中心正方形，
        // 再采样到不超过 1024px 解码，避免一次分配整张高分辨率原图的内存。
        int side = Math.min(width, height);
        var parameters = reader.getDefaultReadParam();
        parameters.setSourceRegion(
            new Rectangle((width - side) / 2, (height - side) / 2, side, side));
        int sample = Math.max(1, (int) (((long) side + 1023) / 1024));
        parameters.setSourceSubsampling(sample, sample, 0, 0);
        source = reader.read(0, parameters);
        if (source == null) throw new IOException();
      } finally {
        reader.dispose();
      }
    } catch (IOException | IllegalArgumentException e) {
      throw new ApiException(400, "BAD_AVATAR", "图片无法读取，请选择有效的 JPG 或 PNG 图片");
    }
    // 居中裁成正方形并重新编码成 512px PNG，不保留原图、文件名或 EXIF 等元数据。
    BufferedImage thumbnail = new BufferedImage(512, 512, BufferedImage.TYPE_INT_ARGB);
    Graphics2D graphics = thumbnail.createGraphics();
    try {
      graphics.setRenderingHint(
          RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
      int side = Math.min(source.getWidth(), source.getHeight());
      int x = (source.getWidth() - side) / 2, y = (source.getHeight() - side) / 2;
      graphics.drawImage(source, 0, 0, 512, 512, x, y, x + side, y + side, null);
    } finally {
      graphics.dispose();
    }
    String key = UUID.randomUUID() + ".png";
    try (var output = Files.newOutputStream(path(key), StandardOpenOption.CREATE_NEW)) {
      if (!ImageIO.write(thumbnail, "png", output)) throw new IOException();
      return key;
    } catch (IOException e) {
      if (!(e instanceof FileAlreadyExistsException))
        try {
          delete(key);
        } catch (IOException ignored) {
        }
      throw new ApiException(503, "AVATAR_STORAGE_UNAVAILABLE", "头像保存失败，请稍后重试");
    }
  }

  private Path path(String key) {
    if (!key.matches("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}\\.png"))
      throw new ApiException(404, "AVATAR_NOT_FOUND", "头像不存在");
    return root.resolve(key);
  }

  public Resource resource(String key) {
    Path file = path(key);
    if (!Files.isRegularFile(file)) throw new ApiException(404, "AVATAR_NOT_FOUND", "头像不存在");
    return new FileSystemResource(file);
  }

  public void delete(String key) throws IOException {
    Files.deleteIfExists(path(key));
  }
}
