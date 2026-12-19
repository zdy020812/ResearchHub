package com.researchhub.aitask;

import jakarta.validation.constraints.*;
import java.time.*;
import java.util.*;

/**
 * 后台任务的状态和协议数据结构。Task 是持久化快照，Summary/Detail 是页面视图，Claim/Callback 等描述 Worker 通信。terminal 判断终态；理解这些结构后再阅读 TaskService 的状态转换。
 *
 * 阅读提示：先分清数据结构、工具方法与框架配置的用途，再通过调用位置理解它参与的流程。
 */
public final class Tasks {

  /**
   * 构造器：初始化此对象或限制工具类实例化；这里不是HTTP接口，也不是数据库查询。
   */
  private Tasks() {}

  // 任务输入：作为一次任务意图保存，后续重试需要保持对应关系。
  public record Input(
    @NotBlank @Size(max = 120) String title,
    @NotBlank @Size(max = 4000) String prompt,
    @Pattern(regexp = "SUCCESS|FAIL|FAIL_ONCE|RETRY_EXHAUSTION") String scenario,
    @Min(1) @Max(30) Integer durationSeconds
  ) {}

  // 任务持久化快照：状态、尝试次数、执行版本和租约描述不同层面的生命周期。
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
    String finishedAt,
    String namespace,
    boolean admitted,
    int maxAttempts,
    long dispatchVersion,
    String leaseToken,
    Instant leaseUntil,
    Instant nextRetryAt,
    String lastMessageId,
    Instant lastDispatchedAt,
    long lastCallbackSeq,
    long eventSeq,
    String output,
    String taskType,
    String workJson
  ) {}

  // 列表摘要：避免把私人输入和完整输出带入所有列表。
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
    String errorCode,
    int attempt,
    int maxAttempts,
    long runVersion,
    String nextRetryAt,
    String leaseUntil,
    boolean admitted,
    long eventSeq,
    String taskType,
    boolean mock
  ) {}

  // 详情响应：包含当前用户有权看到的结果、步骤、尝试与证据。
  public record Detail(
    Summary task,
    String prompt,
    String result,
    boolean mock,
    String output,
    List<Map<String, Object>> steps,
    List<Map<String, Object>> attempts,
    List<Map<String, Object>> citations,
    Map<String, Object> modelInfo
  ) {}

  // 受理结果：任务已经保存不等于后台执行已经完成。
  public record Submitted(Summary task, boolean replayed) {}

  public record Operations(
    String id,
    String owner,
    long ownerId,
    String status,
    int progress,
    String step,
    int attempt,
    int maxAttempts,
    long runVersion,
    String errorCode,
    String createdAt,
    String startedAt,
    String finishedAt,
    String nextRetryAt,
    String leaseUntil,
    boolean admitted
  ) {}

  public record Page<T>(List<T> items, long total, int page, int size) {}

  public record Quota(
    String day,
    String timezone,
    int limit,
    int used,
    int remaining,
    String resetsAt,
    boolean available,
    String policy,
    int reserved,
    int concurrencyLimit
  ) {}

  // Worker领取参数：需要与服务端执行协议和消息身份对应。
  public record ClaimBody(
    @NotBlank @Pattern(regexp = "[A-Za-z0-9._:-]{1,120}") String workerId,
    @NotNull @Min(1) Integer attempt,
    @NotNull @Min(1) Long dispatchVersion
  ) {}

  // 进度回调：携带运行版本、租约与序号，服务端据此拒绝迟到/重复更新。
  public record ProgressBody(
    @NotBlank @Size(max = 120) String workerId,
    @Min(1) long runVersion,
    @NotBlank @Size(max = 36) String leaseToken,
    @Min(1) long seq,
    @Min(0) @Max(99) int progress,
    @NotNull @Pattern(regexp = "PREPARING|SIMULATING|FINALIZING") String step,
    @Size(max = 1000) String delta
  ) {}

  // 完成回调：结果与错误归属于某次有效执行，不可覆盖另一执行者的终态。
  public record FinishBody(
    @NotBlank @Size(max = 120) String workerId,
    @Min(1) long runVersion,
    @NotBlank @Size(max = 36) String leaseToken,
    @NotNull @Pattern(regexp = "SUCCEEDED|FAILED|CANCELLED") String status,
    String result,
    boolean retryable,
    Map<String, Object> data
  ) {
    public FinishBody(
      String workerId,
      long runVersion,
      String leaseToken,
      String status,
      String result,
      boolean retryable
    ) {
      this(workerId, runVersion, leaseToken, status, result, retryable, null);
    }
  }

  // 人工重试参数：复用已有任务，并由服务端检查是否允许重试。
  public record RetryBody(@Min(0) long runVersion) {}

  // 管理员额度配置请求，不能由普通成员自行提高额度。
  public record QuotaBody(
    @Min(0) @Max(1000) int dailyLimit,
    @Min(1) @Max(100) int concurrencyLimit
  ) {}

  public record DeadBody(
    @NotBlank @Pattern(regexp = "[0-9]+-[0-9]+") String messageId,
    @NotNull @Pattern(regexp = "INVALID_MESSAGE|MISSING_TASK") String reason
  ) {}

  public record Claim(
    boolean claimed,
    boolean ack,
    String taskId,
    String status,
    long runVersion,
    String leaseToken,
    int leaseSeconds,
    int attempt,
    int resumeProgress,
    long lastSeq,
    Input input,
    Map<String, Object> work
  ) {}

  public record Callback(String status, boolean shouldCancel, boolean ack, int leaseSeconds) {}

  public record Event(long seq, String type, String payload) {}

  /**
   * 判断状态是否为终态，终态任务不能被迟到回调重新激活。
   */
  public static boolean terminal(String status) {
    return List.of("SUCCEEDED", "FAILED", "CANCELLED").contains(status);
  }

  /**
   * 把绝对时刻格式化为接口时间文本，保留空值语义。
   */
  public static String iso(Instant value) {
    return value == null ? null : value.toString();
  }

  /**
   * 把持久化事实组合成摘要，隐藏详情不需要暴露的字段。
   */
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
      t.errorCode,
      t.attempt,
      t.maxAttempts,
      t.runVersion,
      iso(t.nextRetryAt),
      iso(t.leaseUntil),
      t.admitted,
      t.eventSeq,
      t.taskType,
      t.taskType.equals("MOCK") ||
        (t.workJson != null && t.workJson.replace(" ", "").contains("\"mode\":\"MOCK\""))
    );
  }
}
