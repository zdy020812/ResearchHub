/** M7 的前后端数据契约。数值和单位独立存储，历史修订用于报告与复现。 */
export type Metric = {
  name: string;
  unit: string;
  direction: "HIGHER" | "LOWER" | "NEUTRAL";
  axis: "FINAL" | "STEP" | "EPOCH";
  step: number | null;
  value: number;
};
export type Draft = {
  title: string;
  objective: string;
  dataset: string;
  datasetVersion: string;
  model: string;
  codeVersion: string;
  seed: string;
  protocol: string;
  config: Record<string, unknown>;
  status: string;
  startedAt: string | null;
  finishedAt: string | null;
  logs: string;
  notes: string;
  documentIds: number[];
  reservationId: string;
  postIds: number[];
  metrics: Metric[];
};
export type Snapshot = { id: string; revision: number; experiment: Draft };
export type ExperimentItem = {
  id: string;
  title: string;
  status: string;
  revision: number;
  updated_at: string;
};
export type Comparison = {
  experiments: Snapshot[];
  rows: {
    experimentId: string;
    name: string;
    baseline: Metric | null;
    candidate: Metric | null;
    comparable: boolean;
    reason: string;
    delta: number | null;
    relativePercent: number | null;
  }[];
};
export const statuses: Record<string, string> = {
  PLANNED: "计划中",
  RUNNING: "进行中",
  COMPLETED: "已完成",
  FAILED: "失败",
  CANCELLED: "已取消",
};
export const emptyDraft = (): Draft => ({
  title: "",
  objective: "",
  dataset: "",
  datasetVersion: "",
  model: "",
  codeVersion: "",
  seed: "",
  protocol: "",
  config: {},
  status: "PLANNED",
  startedAt: null,
  finishedAt: null,
  logs: "",
  notes: "",
  documentIds: [],
  reservationId: "",
  postIds: [],
  metrics: [],
});
export type ReportItem = {
  task_id: string;
  title: string;
  kind: string;
  revision: number;
  reviewed: boolean;
  updated_at: string;
  status: string;
  progress: number;
  error_code: string | null;
};
export type Report = ReportItem & {
  body: string | null;
  mode: string;
  from: string;
  to: string;
  documents: { id: number; title: string; revision: number }[];
  experiments: (Snapshot & { code: string })[];
  citations: import("../ai/types").Citation[];
  tools: { tool: string; scope: unknown; summary: string }[];
  changedExperiments: string[];
  errorCode: string | null;
  gpuSnapshot: unknown[];
};
export const dateText = (s: string | null | undefined) =>
  s
    ? new Date(
        s.endsWith("Z") || /[+-]\d\d:\d\d$/.test(s) ? s : s.replace(" ", "T") + "Z",
      ).toLocaleString("zh-CN", { timeZone: "Asia/Shanghai" })
    : "—";
export function downloadJson(name: string, data: unknown) {
  downloadText(name, JSON.stringify(data, null, 2), "application/json");
}
export function downloadText(name: string, text: string, type = "text/markdown;charset=utf-8") {
  const objectUrl = URL.createObjectURL(new Blob([text], { type }));
  const a = document.createElement("a");
  a.href = objectUrl;
  a.download = name;
  a.click();
  setTimeout(() => URL.revokeObjectURL(objectUrl), 1000);
}
