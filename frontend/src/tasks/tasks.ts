export type TaskStatus = "CREATED" | "QUEUED" | "RUNNING" | "CANCEL_REQUESTED" | "RETRY_WAIT" | "SUCCEEDED" | "FAILED" | "CANCELLED";
export type TaskInput = { title: string; prompt: string; scenario: "SUCCESS" | "FAIL" | "FAIL_ONCE" | "RETRY_EXHAUSTION"; durationSeconds: number };
export type TaskSummary = {
  id: string; title?: string; owner?: string; ownerId?: number; status: TaskStatus;
  progress: number; step: string; scenario?: TaskInput["scenario"]; durationSeconds?: number;
  createdAt: string; startedAt: string | null; finishedAt: string | null; errorCode: string | null;
  attempt: number; maxAttempts: number; runVersion: number; nextRetryAt: string | null;
  leaseUntil: string | null; admitted: boolean; eventSeq: number;
};
export type TaskDetail = {
  task: TaskSummary; prompt: string; result: string | null; mock: boolean; output: string | null;
  steps: { step: string; attempt: number; progress: number; checkpoint: string }[];
  attempts: { attempt: number; runVersion: number; status: TaskStatus; errorCode: string | null; startedAt: string; finishedAt: string | null }[];
};
export type Quota = { day: string; timezone: string; limit: number; used: number; remaining: number; resetsAt: string; available: boolean; policy: string; reserved: number; concurrencyLimit: number };
export const labels: Record<TaskStatus, string> = { CREATED: "确认中", QUEUED: "排队中", RUNNING: "执行中", CANCEL_REQUESTED: "取消中", RETRY_WAIT: "等待重试", SUCCEEDED: "已完成", FAILED: "失败", CANCELLED: "已取消" };
export const colors: Record<TaskStatus, string> = { CREATED: "processing", QUEUED: "default", RUNNING: "processing", CANCEL_REQUESTED: "warning", RETRY_WAIT: "warning", SUCCEEDED: "success", FAILED: "error", CANCELLED: "default" };
export const terminal = (status: TaskStatus) => ["SUCCEEDED", "FAILED", "CANCELLED"].includes(status);
export const time = (value: string | null) => value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "—";
export const taskLabel = (task: TaskSummary) => task.step === "WAITING_SLOT" ? "等待资源" : labels[task.status];
export const failureLabel = (code: string | null) => ({ MOCK_FAILURE: "模拟失败", MOCK_TRANSIENT: "模拟暂时故障", LEASE_EXPIRED: "执行连接中断，租约已到期", SLOT_WAIT: "等待可用运行槽位", MANUAL_RETRY: "用户发起重试", DAILY_QUOTA_EXHAUSTED: "今日任务额度已用完", ADMISSION_EXPIRED: "受理确认已过期" }[code || ""] || code || "—");
