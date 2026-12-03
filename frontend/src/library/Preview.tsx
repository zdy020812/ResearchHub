import { useEffect, useState } from "react";
import { Alert, Button, Drawer, Space, Spin, Tag, Typography } from "antd";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import PdfReader from "./PdfReader";
import { api } from "../api";
import type { DocumentView } from "./documents";
function Markdown({ id }: { id: number }) {
  const [text, setText] = useState(""),
    [error, setError] = useState(""),
    [busy, setBusy] = useState(true);
  useEffect(() => {
    const controller = new AbortController();
    fetch(`/api/documents/${id}/content`, {
      credentials: "same-origin",
      signal: controller.signal,
    })
      .then(async (r) => {
        if (!r.ok) throw new Error("正文加载失败，请关闭后重试");
        return r.text();
      })
      .then(setText)
      .catch((e) => {
        if (e.name !== "AbortError") setError(e.message);
      })
      .finally(() => setBusy(false));
    return () => controller.abort();
  }, [id]);
  return (
    <Spin spinning={busy}>
      {error ? (
        <Alert type="error" message={error} />
      ) : (
        <article className="markdownPreview">
          <ReactMarkdown
            skipHtml
            remarkPlugins={[remarkGfm]}
            components={{
              img: ({ alt }) => (
                <span className="imagePlaceholder">
                  [图片：{alt || "未命名"}，预览不加载外部图片]
                </span>
              ),
              a: ({ children, href }) => (
                <a href={href} target="_blank" rel="noreferrer noopener">
                  {children}
                </a>
              ),
            }}
          >
            {text}
          </ReactMarkdown>
        </article>
      )}
    </Spin>
  );
}
export default function Preview({
  id,
  onClose,
}: {
  id: number;
  onClose: () => void;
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
      className={d?.format === "PDF" ? "pdfPreviewDrawer" : undefined}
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
              原文件预览 · 尚未建立 AI 索引
            </Typography.Text>
          </Space>
          {d.format === "PDF" ? <PdfReader id={id} /> : <Markdown id={id} />}
        </>
      )}
    </Drawer>
  );
}
