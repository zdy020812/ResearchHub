/**
 * 文档完整描述面板。按当前资料ID读取详情，保留列表本身的筛选和滚动状态。
 * 桌面侧边展示、手机底部展示；打开原文时通过回调衔接现有预览。
 */
import { useEffect, useRef, useState } from "react";
import { Alert, Button, Drawer, Space, Spin, Tag, Typography } from "antd";
import { ReadOutlined } from "@ant-design/icons";
import { api } from "../api";
import type { DocumentView } from "./documents";

/**
 * 渲染DocumentDetails组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function DocumentDetails({
  id,
  onClose,
  onPreview,
}: {
  id: number;
  onClose: () => void;
  onPreview: (id: number) => void;
}) {
  const [open, setOpen] = useState(true),
    [view, setView] = useState<DocumentView>(),
    [error, setError] = useState(""),
    [retry, setRetry] = useState(0);
  const [mobile, setMobile] = useState(() => window.matchMedia("(max-width: 600px)").matches);
  const nextAction = useRef<"close" | "preview">("close");
  useEffect(() => {
    const media = window.matchMedia("(max-width: 600px)");
    const update = () => setMobile(media.matches);
    media.addEventListener("change", update);
    return () => media.removeEventListener("change", update);
  }, []);
  useEffect(() => {
    let active = true;
    const controller = new AbortController();
    setView(undefined);
    setError("");
    // 使用现有鉴权详情接口读取最新资料，文档已删除或下架时显示真实错误与重试入口。
    api<DocumentView>(`/documents/${id}`, { signal: controller.signal })
      .then((data) => {
        if (active) setView(data);
      })
      .catch((e) => {
        if (active) setError(e.message);
      });
    return () => {
      active = false;
      controller.abort();
    };
  }, [id, retry]);
  const d = view?.document;
  /**
   * 清理当前弹窗/面板状态并交还控制给父组件。
   */
  function close(preview = false) {
    if (!open) return;
    nextAction.current = preview ? "preview" : "close";
    setOpen(false);
  }
  return (
    <Drawer
      open={open}
      onClose={() => close()}
      rootClassName="documentDetailsDrawer"
      title="文档详情"
      placement={mobile ? "bottom" : "right"}
      width={560}
      height={mobile ? "85dvh" : undefined}
      afterOpenChange={(visible) => {
        if (!visible) {
          if (nextAction.current === "preview") onPreview(id);
          else onClose();
        }
      }}
      footer={
        <div className="documentDetailsFooter">
          <Button onClick={() => close()} disabled={!open}>
            关闭
          </Button>
          <Button
            type="primary"
            icon={<ReadOutlined aria-hidden="true" />}
            disabled={!d || !open}
            onClick={() => close(true)}
          >
            预览原文
          </Button>
        </div>
      }
    >
      {error ? (
        <Alert
          type="error"
          showIcon
          message="暂时无法读取文档详情"
          description={error}
          action={<Button onClick={() => setRetry((value) => value + 1)}>重试</Button>}
        />
      ) : !d ? (
        <div className="documentDetailsLoading">
          <Spin />
          <Typography.Text type="secondary">正在加载文档信息</Typography.Text>
        </div>
      ) : (
        <>
          <Space wrap size={[4, 8]}>
            <Tag color={d.visibility === "PRIVATE" ? "blue" : "green"}>
              {d.visibility === "PRIVATE" ? "私人文档" : "公共文档"}
            </Tag>
            <Tag>{d.format}</Tag>
            {d.status === "UNPUBLISHED" && <Tag>已下架</Tag>}
          </Space>
          <Typography.Title level={3} className="documentDetailsTitle">
            {d.title}
          </Typography.Title>
          <div className="documentDetailsByline">
            {d.authors || "未填写作者"}
            {d.publicationYear ? ` · ${d.publicationYear}` : ""}
          </div>
          {!!d.tags.length && (
            <Space wrap size={[4, 8]} className="documentDetailsTags">
              {d.tags.map((tag) => (
                <Tag key={tag}>{tag}</Tag>
              ))}
            </Space>
          )}
          <section className="documentDetailsSection" aria-label="完整描述">
            <Typography.Title level={5}>描述</Typography.Title>
            <div className="documentFullDescription">{d.description || "暂无描述"}</div>
          </section>
          <div className="documentDetailsFile">
            {d.format}
            {d.pageCount ? ` · ${d.pageCount} 页` : ""} · {(d.sizeBytes / 1024).toFixed(1)} KB
          </div>
        </>
      )}
    </Drawer>
  );
}
