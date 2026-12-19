package com.researchhub.document;

import static com.researchhub.document.Documents.*;

import com.researchhub.common.ApiException;
import java.io.*;
import java.nio.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;
import org.apache.pdfbox.Loader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文档原文件存储。校验格式与体积，生成存储键和内容摘要，并提供受控路径下的读取/删除。文件与数据库事务分离，相关回滚补偿请结合 DocumentService 阅读。
 *
 * 阅读提示：先看构造器中注入的依赖，再从对外方法跟踪调用；注释解释规则，实际条件以紧邻的代码为准。
 */
@Component
public class DocumentStorage {

  private final Path root;

  /**
   * 构造器：由 Spring 注入下面声明的依赖与配置；保存引用，供本类的方法协作使用。
   */
  public DocumentStorage(@Value("${app.storage-root}") String root) throws IOException {
    this.root = Path.of(root).toAbsolutePath().normalize();
    Files.createDirectories(this.root);
  }

  public record Stored(FileInfo file, String sha256) {}

  /**
   * 校验后保存上传文件/采样数据，存储位置由当前模块决定。
   */
  public Stored store(MultipartFile upload) {
    String name = Optional.ofNullable(upload.getOriginalFilename())
      .orElse("document")
      .replace('\\', '/');
    name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "");
    if (name.isBlank() || name.length() > 255) throw new ApiException(
      400,
      "BAD_FILE",
      "文件名无效"
    );
    String lower = name.toLowerCase(Locale.ROOT);
    boolean pdf = lower.endsWith(".pdf"),
      md = lower.endsWith(".md") || lower.endsWith(".markdown");
    if (!pdf && !md) throw new ApiException(400, "BAD_FILE", "仅支持 PDF 和 Markdown 文件");
    if (
      upload.isEmpty() || upload.getSize() > (pdf ? 20L : 2L) * 1024 * 1024
    ) throw new ApiException(400, "BAD_FILE", "PDF 最大 20 MB，Markdown 最大 2 MB，且文件不能为空");
    boolean validated = false;
    String key = null;
    try {
      byte[] bytes = upload.getBytes();
      Integer pages = null;
      if (pdf) {
        if (
          bytes.length < 5 || !new String(bytes, 0, 5, StandardCharsets.US_ASCII).equals("%PDF-")
        ) throw new IOException();
        try (var document = Loader.loadPDF(bytes)) {
          if (document.isEncrypted() || document.getNumberOfPages() < 1) throw new IOException();
          pages = document.getNumberOfPages();
        }
      } else {
        StandardCharsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes));
        if (new String(bytes, StandardCharsets.UTF_8).indexOf('\0') >= 0) throw new IOException();
      }
      validated = true;
      key = UUID.randomUUID() + (pdf ? ".pdf" : ".md");
      // UUID 文件名阻止路径穿越；文件位于静态站点目录以外，只能经鉴权接口读取。
      Files.write(path(key), bytes, StandardOpenOption.CREATE_NEW);
      String hash = HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
      );
      return new Stored(
        new FileInfo(key, name, pdf ? "PDF" : "MARKDOWN", bytes.length, pages),
        hash
      );
    } catch (Exception e) {
      if (validated) {
        if (key != null && !(e instanceof java.nio.file.FileAlreadyExistsException)) try {
          Files.deleteIfExists(path(key));
        } catch (IOException ignored) {}
        throw new ApiException(503, "FILE_STORAGE_UNAVAILABLE", "文件存储暂不可用，请稍后重试");
      }
      throw new ApiException(400, "BAD_FILE", "文件损坏、加密或不是有效的 PDF / UTF-8 Markdown");
    }
  }

  /**
   * 把受控文件键映射到存储目录中的路径，校验目录边界。
   */
  private Path path(String key) {
    if (!key.matches("[a-f0-9-]{36}\\.(pdf|md)")) throw new IllegalArgumentException(
      "Invalid object key"
    );
    Path path = root.resolve(key).normalize();
    if (!path.startsWith(root)) throw new IllegalArgumentException("Invalid path");
    return path;
  }

  /**
   * 构造可由 Web 层返回的文件资源。
   */
  public org.springframework.core.io.Resource resource(String key) {
    Path path = path(key);
    if (!Files.isRegularFile(path)) throw new ApiException(
      404,
      "FILE_MISSING",
      "文件暂不可用，请联系管理员"
    );
    return new org.springframework.core.io.FileSystemResource(path);
  }

  /**
   * 删除或标记删除目标记录，关联文件与投影按模块规则处理。
   */
  public void delete(String key) throws IOException {
    Files.deleteIfExists(path(key));
  }
}
