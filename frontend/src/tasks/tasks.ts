/**
 * 任务页面共享数据契约。区分任务摘要、详情、尝试、配额、提交结果和事件内容。
 * 状态联合类型帮助组件覆盖不同分支，最终状态转换仍由后端状态机决定。
 */
export type TaskStatus =
  | "CREATED"
  | "QUEUED"
  | "RUNNING"
  | "CANCEL_REQUESTED"
  | "RETRY_WAIT"
  | "SUCCEEDED"
  | "FAILED"
  | "CANCELLED";
export type TaskInput = {
  title: string;
  prompt: string;
  scenario: "SUCCESS" | "FAIL" | "FAIL_ONCE" | "RETRY_EXHAUSTION";
  durationSeconds: number;
};
export type TaskSummary = {
  id: string;
  title?: string;
  owner?: string;
  ownerId?: number;
  status: TaskStatus;
  progress: number;
  step: string;
  scenario?: TaskInput["scenario"];
  durationSeconds?: number;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
  errorCode: string | null;
  attempt: number;
  maxAttempts: number;
  runVersion: number;
  nextRetryAt: string | null;
  leaseUntil: string | null;
  admitted: boolean;
  eventSeq: number;
  taskType: string;
  mock: boolean;
};
export type TaskDetail = {
  task: TaskSummary;
  prompt: string;
  result: string | null;
  mock: boolean;
  output: string | null;
  citations: import("../ai/types").Citation[];
  modelInfo: {
    mode?: string;
    name?: string;
    model?: string;
    provider?: string;
    retrieval?: import("../ai/AnswerContent").RetrievalCoverage;
  };
  steps: { step: string; attempt: number; progress: number; checkpoint: string }[];
  attempts: {
    attempt: number;
    runVersion: number;
    status: TaskStatus;
    errorCode: string | null;
    startedAt: string;
    finishedAt: string | null;
  }[];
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
  reserved: number;
  concurrencyLimit: number;
};
export const labels: Record<TaskStatus, string> = {
  CREATED: "确认中",
  QUEUED: "排队中",
  RUNNING: "执行中",
  CANCEL_REQUESTED: "取消中",
  RETRY_WAIT: "等待重试",
  SUCCEEDED: "已完成",
  FAILED: "失败",
  CANCELLED: "已取消",
};
export const colors: Record<TaskStatus, string> = {
  CREATED: "processing",
  QUEUED: "default",
  RUNNING: "processing",
  CANCEL_REQUESTED: "warning",
  RETRY_WAIT: "warning",
  SUCCEEDED: "success",
  FAILED: "error",
  CANCELLED: "default",
};
export const terminal = (status: TaskStatus) =>
  ["SUCCEEDED", "FAILED", "CANCELLED"].includes(status);
export const time = (value: string | null) =>
  value ? new Date(value).toLocaleString("zh-CN", { hour12: false }) : "—";
export const taskLabel = (task: TaskSummary) =>
  task.step === "WAITING_SLOT" ? "等待资源" : labels[task.status];
export const failureLabel = (code: string | null) =>
  ({
    PDF_NO_TEXT: "文档未提取出足够文本，可能是扫描件，当前不包含 OCR",
    PDF_PARSE_FAILED: "文档解析失败",
    DOCUMENT_TOO_LARGE: "文档解析超出处理限制",
    DOCUMENT_FILE_LIMIT: "原文件超过 20 MB，请拆分后重试",
    DOCUMENT_PAGE_LIMIT: "PDF 超过 500 页，请拆分后重试",
    DOCUMENT_TEXT_LIMIT: "提取正文超过 35 万字符，请拆分后重试",
    DOCUMENT_CHUNK_LIMIT: "文档分块超过 400 个，请拆分后重试",
    INDEX_TOO_LARGE: "分块正文总量超过 35 万字符，请拆分后重试",
    PDF_ENCRYPTED: "PDF 已加密，请提供可读取的文档",
    AI_SERVICE_UNAVAILABLE: "AI 内部服务暂不可用",
    MODEL_RATE_LIMIT: "模型请求频率或额度限制",
    MODEL_CONTEXT_LIMIT: "输入上下文超出预算，请减少资料范围",
    MODEL_TOKEN_BUDGET: "今日模型 Token 预算不足，请联系管理员",
    MODEL_AUTH_FAILED: "模型凭据不可用，请联系管理员",
    MODEL_UPSTREAM_FAILED: "模型连接中断或返回异常",
    SOURCE_CHANGED: "源文档已变更或下架，请重新选择资料",
    EMBEDDING_CHANGED: "Embedding 配置已改变，需要重新索引",
    MODEL_CHANGED: "绑定的模型配置已修改，请重新提交",
    MODEL_NOT_FOUND: "绑定的模型配置不存在，请联系管理员",
    BAD_MODEL_URL: "模型 API 地址无效，请联系管理员",
    MODEL_DECRYPTION_FAILED: "模型凭据无法解密，请管理员检查主密钥",
    MOCK_FAILURE: "模拟失败",
    MOCK_TRANSIENT: "模拟暂时故障",
    LEASE_EXPIRED: "执行连接中断，租约已到期",
    SLOT_WAIT: "等待可用运行槽位",
    MANUAL_RETRY: "用户发起重试",
    DAILY_QUOTA_EXHAUSTED: "今日任务额度已用完",
    ADMISSION_EXPIRED: "受理确认已过期",
  })[code || ""] ||
  code ||
  "—";
