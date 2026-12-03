export type TaskStatus =
  | "QUEUED"
  | "RUNNING"
  | "CANCEL_REQUESTED"
  | "SUCCEEDED"
  | "FAILED"
  | "CANCELLED";
export type TaskInput = {
  title: string;
  prompt: string;
  scenario: "SUCCESS" | "FAIL";
  durationSeconds: number;
};
export type TaskSummary = {
  id: string;
  title?: string;
  owner?: string;
  status: TaskStatus;
  progress: number;
  step: string;
  scenario?: "SUCCESS" | "FAIL";
  durationSeconds?: number;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
  errorCode: string | null;
};
export type TaskDetail = {
  task: TaskSummary;
  prompt: string;
  result: string | null;
  mock: boolean;
};
export type Quota = {
  day: string;
  timezone: string;
  limit: number;
  used: number;
  remaining: number;
  resetsAt: string;
  available: boolean;
  policy: string;
};
export const labels: Record<TaskStatus, string> = {
  QUEUED: "排队中",
  RUNNING: "执行中",
  CANCEL_REQUESTED: "取消中",
  SUCCEEDED: "已完成",
  FAILED: "失败",
  CANCELLED: "已取消",
};
export const colors: Record<TaskStatus, string> = {
  QUEUED: "default",
  RUNNING: "processing",
  CANCEL_REQUESTED: "warning",
  SUCCEEDED: "success",
  FAILED: "error",
  CANCELLED: "default",
};
export const terminal = (status: TaskStatus) =>
  ["SUCCEEDED", "FAILED", "CANCELLED"].includes(status);
export const time = (value: string | null) =>
  value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "—";
