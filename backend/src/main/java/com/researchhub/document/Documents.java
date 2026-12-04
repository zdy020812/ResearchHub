package com.researchhub.document;

import jakarta.validation.constraints.*;
import java.util.List;

public final class Documents {
  private Documents() {}

  public record Access(long id, long ownerId, String visibility, String status, long revision) {}

  // 仅缓存元数据；object_key 不进入缓存、接口或日志。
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
      String indexStatus) {
    public Metadata withIndexStatus(String value){return new Metadata(id,ownerId,visibility,status,title,authors,publicationYear,description,tags,revision,createdAt,updatedAt,originalName,format,sizeBytes,pageCount,value);}
  }

  public record View(Metadata document, boolean favorite, boolean canEdit) {}

  public record Edit(
      @NotBlank @Size(max = 200) String title,
      @Size(max = 300) String authors,
      @Min(1000) @Max(2200) Integer publicationYear,
      @Size(max = 2000) String description,
      @Size(max = 12) List<@NotBlank @Size(max = 30) String> tags,
      @Min(1) long revision) {}

  public record Status(@NotNull Boolean published, @Min(1) long revision) {}

  public record Page(List<View> items, long total, int page, int size) {}

  public record FileInfo(
      String objectKey, String originalName, String format, long sizeBytes, Integer pageCount) {}
}
