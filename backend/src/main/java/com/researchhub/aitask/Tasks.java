package com.researchhub.aitask;

import jakarta.validation.constraints.*;
import java.time.*;
import java.util.*;

public final class Tasks {
  private Tasks() {}
  public record Input(@NotBlank @Size(max=120) String title,
      @NotBlank @Size(max=4000) String prompt,
      @Pattern(regexp="SUCCESS|FAIL|FAIL_ONCE|RETRY_EXHAUSTION") String scenario,
      @Min(1) @Max(30) Integer durationSeconds) {}
  public record Task(String id,long userId,String idempotencyKey,String requestHash,String title,
      String prompt,String scenario,int durationSeconds,LocalDate quotaDay,String status,int progress,
      String step,int attempt,long runVersion,String workerId,String result,String errorCode,
      String createdAt,String startedAt,String finishedAt,String namespace,boolean admitted,
      int maxAttempts,long dispatchVersion,String leaseToken,Instant leaseUntil,Instant nextRetryAt,
      String lastMessageId,Instant lastDispatchedAt,long lastCallbackSeq,long eventSeq,String output,String taskType,String workJson) {}
  public record Summary(String id,String title,String status,int progress,String step,String scenario,
      int durationSeconds,String quotaDay,String createdAt,String startedAt,String finishedAt,
      String errorCode,int attempt,int maxAttempts,long runVersion,String nextRetryAt,String leaseUntil,
      boolean admitted,long eventSeq,String taskType,boolean mock) {}
  public record Detail(Summary task,String prompt,String result,boolean mock,String output,
      List<Map<String,Object>> steps,List<Map<String,Object>> attempts,List<Map<String,Object>> citations,Map<String,Object> modelInfo) {}
  public record Submitted(Summary task,boolean replayed) {}
  public record Operations(String id,String owner,long ownerId,String status,int progress,String step,
      int attempt,int maxAttempts,long runVersion,String errorCode,String createdAt,String startedAt,
      String finishedAt,String nextRetryAt,String leaseUntil,boolean admitted) {}
  public record Page<T>(List<T> items,long total,int page,int size) {}
  public record Quota(String day,String timezone,int limit,int used,int remaining,String resetsAt,
      boolean available,String policy,int reserved,int concurrencyLimit) {}
  public record ClaimBody(@NotBlank @Pattern(regexp="[A-Za-z0-9._:-]{1,120}") String workerId,
      @NotNull @Min(1) Integer attempt,@NotNull @Min(1) Long dispatchVersion) {}
  public record ProgressBody(@NotBlank @Size(max=120) String workerId,@Min(1) long runVersion,
      @NotBlank @Size(max=36) String leaseToken,@Min(1) long seq,@Min(0) @Max(99) int progress,
      @NotNull @Pattern(regexp="PREPARING|SIMULATING|FINALIZING") String step,
      @Size(max=1000) String delta) {}
  public record FinishBody(@NotBlank @Size(max=120) String workerId,@Min(1) long runVersion,
      @NotBlank @Size(max=36) String leaseToken,
      @NotNull @Pattern(regexp="SUCCEEDED|FAILED|CANCELLED") String status,
      String result,boolean retryable,Map<String,Object> data) {
    public FinishBody(String workerId,long runVersion,String leaseToken,String status,String result,boolean retryable){this(workerId,runVersion,leaseToken,status,result,retryable,null);}
  }
  public record RetryBody(@Min(0) long runVersion) {}
  public record QuotaBody(@Min(0) @Max(1000) int dailyLimit,@Min(1) @Max(100) int concurrencyLimit) {}
  public record DeadBody(@NotBlank @Pattern(regexp="[0-9]+-[0-9]+") String messageId,
      @NotNull @Pattern(regexp="INVALID_MESSAGE|MISSING_TASK") String reason) {}
  public record Claim(boolean claimed,boolean ack,String taskId,String status,long runVersion,
      String leaseToken,int leaseSeconds,int attempt,int resumeProgress,long lastSeq,Input input,Map<String,Object> work) {}
  public record Callback(String status,boolean shouldCancel,boolean ack,int leaseSeconds) {}
  public record Event(long seq,String type,String payload) {}
  public static boolean terminal(String status) {return List.of("SUCCEEDED","FAILED","CANCELLED").contains(status);}
  public static String iso(Instant value) {return value==null?null:value.toString();}
  public static Summary summary(Task t) {
    return new Summary(t.id,t.title,t.status,t.progress,t.step,t.scenario,t.durationSeconds,
        t.quotaDay.toString(),t.createdAt,t.startedAt,t.finishedAt,t.errorCode,t.attempt,t.maxAttempts,
        t.runVersion,iso(t.nextRetryAt),iso(t.leaseUntil),t.admitted,t.eventSeq,t.taskType,t.taskType.equals("MOCK")||t.workJson!=null&&t.workJson.replace(" ","").contains("\"mode\":\"MOCK\""));
  }
}
