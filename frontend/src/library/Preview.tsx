import { useEffect, useState } from "react";
import { Alert, Button, Drawer, Space, Spin, Tag, Typography } from "antd";
import PdfReader from "./PdfReader";
import { api } from "../api";
import type { DocumentView } from "./documents";
import MarkdownReader from "./MarkdownReader";
export default function Preview({
  id,
  onClose, initialPage, initialAnchor,
}: {
  id: number;
  onClose: () => void; initialPage?: number; initialAnchor?: string;
}) {
  const [view, setView] = useState<DocumentView>(),
    [error, setError] = useState("");
  useEffect(() => {
    api<DocumentView>(`/documents/${id}`)
      .then(setView)
      .catch((e) => setError(e.message));
  }, [id]);
  const d = view?.document;
  return (
    <Drawer
      open
      push={false}
      className={
        d?.format === "PDF" ? "pdfPreviewDrawer" : "markdownPreviewDrawer"
      }
      width="min(1100px, 100vw)"
      onClose={onClose}
      title={d?.title ?? "文档预览"}
      destroyOnClose
      extra={
        d && <Button href={`/api/documents/${id}/download`}>下载原文件</Button>
      }
    >
      {error ? (
        <Alert type="error" showIcon message={error} />
      ) : !d ? (
        <Spin />
      ) : (
        <>
          <Space className="previewMetadata" wrap style={{ marginBottom: 18 }}>
            <Tag color={d.visibility === "PRIVATE" ? "blue" : "green"}>
              {d.visibility === "PRIVATE" ? "私人文档" : "公共文档"}
            </Tag>
            <Tag>{d.format}</Tag>
            {d.authors && (
              <Typography.Text type="secondary">{d.authors}</Typography.Text>
            )}
            {d.publicationYear && (
              <Typography.Text type="secondary">
                {d.publicationYear}
              </Typography.Text>
            )}
            <Typography.Text type="secondary">
              {d.indexStatus === "READY" ? "AI 索引已就绪" : d.indexStatus === "INDEXING" || d.indexStatus === "QUEUED" ? "正在建立 AI 索引" : "原文件预览 · 尚未建立 AI 索引"}
            </Typography.Text>
          </Space>
          {d.format === "PDF" ? (
            <PdfReader id={id} initialPage={initialPage} />
          ) : (
            <MarkdownReader id={id} initialAnchor={initialAnchor} />
          )}
        </>
      )}
    </Drawer>
  );
}
