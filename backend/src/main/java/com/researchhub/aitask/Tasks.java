package com.researchhub.aitask;

import jakarta.validation.constraints.*;
import java.time.LocalDate;
import java.util.List;

public final class Tasks {
  private Tasks() {}

  public record Input(
      @NotBlank @Size(max = 120) String title,
      @NotBlank @Size(max = 4000) String prompt,
      @Pattern(regexp = "SUCCESS|FAIL") String scenario,
      @Min(1) @Max(30) Integer durationSeconds) {}

  public record Task(
      String id,
      long userId,
      String idempotencyKey,
      String requestHash,
      String title,
      String prompt,
      String scenario,
      int durationSeconds,
      LocalDate quotaDay,
      String status,
      int progress,
      String step,
      int attempt,
      long runVersion,
      String workerId,
      String result,
      String errorCode,
      String createdAt,
      String startedAt,
      String finishedAt) {}

  public record Summary(
      String id,
      String title,
      String status,
      int progress,
      String step,
      String scenario,
      int durationSeconds,
      String quotaDay,
      String createdAt,
      String startedAt,
      String finishedAt,
      String errorCode) {}

  public record Detail(Summary task, String prompt, String result, boolean mock) {}

  public record Submitted(Summary task, boolean replayed) {}

  public record Operations(
      String id,
      String owner,
      String status,
      int progress,
      String step,
      int attempt,
      long runVersion,
      String errorCode,
      String createdAt,
      String startedAt,
      String finishedAt) {}

  public record Page<T>(List<T> items, long total, int page, int size) {}

  public record Quota(
      String day,
      String timezone,
      int limit,
      int used,
      int remaining,
      String resetsAt,
      boolean available,
      String policy) {}

  public record ClaimBody(@NotBlank @Size(max = 120) String workerId) {}

  public record ProgressBody(
      @NotBlank @Size(max = 120) String workerId,
      @Min(1) long runVersion,
      @Min(0) @Max(99) int progress,
      @NotNull @Pattern(regexp = "PREPARING|SIMULATING|FINALIZING") String step) {}

  public record FinishBody(
      @NotBlank @Size(max = 120) String workerId,
      @Min(1) long runVersion,
      @NotNull @Pattern(regexp = "SUCCEEDED|FAILED|CANCELLED") String status,
      @Size(max = 20000) String result) {}

  public record Claim(
      boolean claimed, String taskId, String status, long runVersion, Input input) {}

  public record Callback(String status, boolean shouldCancel) {}

  public static boolean terminal(String status) {
    return List.of("SUCCEEDED", "FAILED", "CANCELLED").contains(status);
  }

  public static Summary summary(Task t) {
    return new Summary(
        t.id,
        t.title,
        t.status,
        t.progress,
        t.step,
        t.scenario,
        t.durationSeconds,
        t.quotaDay.toString(),
        t.createdAt,
        t.startedAt,
        t.finishedAt,
        t.errorCode);
  }
}
