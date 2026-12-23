/**
 * 资料库接口类型与请求封装。统一元数据、列表、文件上传等跨组件契约。
 * FormData 传二进制，JSON 传元数据；不要手工拼 multipart 边界。
 */
import { api } from "../api";
export type Metadata = {
  id: number;
  ownerId: number;
  visibility: "PRIVATE" | "PUBLIC";
  status: "ACTIVE" | "UNPUBLISHED";
  title: string;
  authors: string;
  publicationYear: number | null;
  description: string;
  tags: string[];
  revision: number;
  createdAt: string;
  updatedAt: string;
  originalName: string;
  format: "PDF" | "MARKDOWN";
  sizeBytes: number;
  pageCount: number | null;
  indexStatus: "NOT_INDEXED" | "QUEUED" | "INDEXING" | "READY" | "FAILED" | "CANCELLED" | "STALE";
};
// 公共文档可见范围独立版本，成员编号仅在管理员接口中返回。
export type Audience = {
  scope: "ALL" | "SELECTED";
  memberIds: number[];
  revision: number;
};
export type AudienceMember = {
  id: number;
  nickname: string;
  email: string;
  enabled: boolean;
};
export type DocumentView = {
  document: Metadata;
  favorite: boolean;
  canEdit: boolean;
  audience?: Audience | null;
};
export type Edit = {
  title: string;
  authors?: string;
  publicationYear?: number;
  description?: string;
  tags?: string[];
  revision: number;
  audience?: Audience;
};
export async function uploadDocument(
  file: File,
  metadata: Edit,
  isPublic: boolean,
  progress: (v: number) => void,
): Promise<DocumentView> {
  await api("/auth/csrf");
  const form = new FormData();
  form.append("file", file);
  form.append("metadata", new Blob([JSON.stringify(metadata)], { type: "application/json" }));
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open("POST", isPublic ? "/api/admin/documents" : "/api/documents");
    xhr.withCredentials = true;
    const csrf =
      document.cookie
        .split("; ")
        .find((c) => c.startsWith("rh_csrf="))
        ?.split("=")[1] ?? "";
    xhr.setRequestHeader("X-CSRF-Token", csrf);
    xhr.upload.onprogress = (e) => {
      if (e.lengthComputable) progress(Math.min(99, Math.round((100 * e.loaded) / e.total)));
    };
    xhr.timeout = 60000;
    xhr.onload = () => {
      let body;
      try {
        body = JSON.parse(xhr.responseText);
      } catch {
        reject(new Error("上传失败，请重试"));
        return;
      }
      if (xhr.status >= 200 && xhr.status < 300) {
        progress(100);
        resolve(body);
      } else {
        if (xhr.status === 401) window.dispatchEvent(new Event("auth-expired"));
        reject(new Error(body.message || "上传失败，请重试"));
      }
    };
    xhr.onerror = () => reject(new Error("网络连接失败，请重试"));
    xhr.ontimeout = () => reject(new Error("上传超时，请重试"));
    xhr.send(form);
  });
}
