/**
 * 资料问答的 TypeScript 数据契约。定义文档、会话、轮次、模型与证据等结构，便于跨组件一致使用。
 * 类型只在编译时约束开发者，运行时权限和输入检查仍由后端负责。
 */
export type Citation = {
  code: string;
  chunkId: string;
  documentId: number;
  revision: number;
  title: string;
  page: number | null;
  section: string;
  anchor: string;
  quote: string;
};
export type AiDocument = {
  id: number;
  title: string;
  revision: number;
  format: string;
  indexStatus: string;
  chunkCount: number;
  taskId: string | null;
  canIndex: boolean;
  visibility: string;
  indexInfo?: { sourceComplete?: boolean; sourceCharacters?: number; sourceSections?: number };
};
export const indexLabel = (status: string) =>
  ({
    NOT_INDEXED: "未建立索引",
    QUEUED: "等待索引",
    INDEXING: "正在解析索引",
    READY: "可用于问答",
    FAILED: "索引失败",
    CANCELLED: "索引已取消",
    STALE: "需要重新索引",
  })[status] || status;
