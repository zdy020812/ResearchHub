package com.researchhub.common;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.util.Locale;
import java.util.Set;
import java.util.function.Supplier;
import javax.imageio.*;
import javax.imageio.stream.ImageInputStream;
import org.springframework.web.multipart.MultipartFile;

/** 社区与即时通讯共享的图片校验及归一化，避免重复实现格式、大小和像素处理规则。 */
public final class ImageNormalizer {

  private static final long MAX_IMAGE_BYTES = 10L * 1024 * 1024;
  private static final long MAX_NORMALIZED_BYTES = 20L * 1024 * 1024;

  private ImageNormalizer() {}

  /** 解码 PNG/JPEG，并按原有规则缩小到最长边 2048px 后重新编码，调用者负责业务权限和持久化。 */
  public static byte[] normalize(MultipartFile file, Supplier<ApiException> invalid) {
    return normalize(file, invalid, 2048);
  }

  /** 群头像使用更小的最长边，仍经过同样的格式检测、解码和重编码。 */
  public static byte[] normalize(
    MultipartFile file,
    Supplier<ApiException> invalid,
    int longestEdge
  ) {
    if (file == null || file.isEmpty() || file.getSize() > MAX_IMAGE_BYTES) throw invalid.get();
    byte[] normalized;
    try (ImageInputStream stream = ImageIO.createImageInputStream(file.getInputStream())) {
      var readers = ImageIO.getImageReaders(stream);
      if (!readers.hasNext()) throw invalid.get();
      ImageReader reader = readers.next();
      try {
        reader.setInput(stream, true, true);
        String format = reader.getFormatName().toLowerCase(Locale.ROOT);
        if (!Set.of("jpeg", "jpg", "png").contains(format)) throw invalid.get();
        int width = reader.getWidth(0),
          height = reader.getHeight(0);
        if (width < 1 || height < 1) throw invalid.get();
        var param = reader.getDefaultReadParam();
        int step = Math.max(1, (int) Math.ceil(Math.max(width, height) / (double) longestEdge));
        param.setSourceSubsampling(step, step, 0, 0);
        BufferedImage image = reader.read(0, param);
        int w = image.getWidth(),
          h = image.getHeight();
        var output = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D graphics = output.createGraphics();
        try {
          graphics.drawImage(image, 0, 0, null);
        } finally {
          graphics.dispose();
        }
        var bytes = new ByteArrayOutputStream();
        ImageIO.write(output, "png", bytes);
        normalized = bytes.toByteArray();
        if (normalized.length > MAX_NORMALIZED_BYTES) throw invalid.get();
      } finally {
        reader.dispose();
      }
    } catch (ApiException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw invalid.get();
    }
    return normalized;
  }
}
