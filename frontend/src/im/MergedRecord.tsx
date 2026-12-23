import { useEffect, useState } from "react";
import { Alert, Avatar, Button, Image, Modal, Spin, Typography } from "antd";
import { FileTextOutlined, RightOutlined } from "@ant-design/icons";
import { api } from "../api";
import { chatTime, type MergedItem, type MergedSummary } from "./types";

const { Text } = Typography;

/** 合并记录气泡仅显示简洁摘要，用户主动打开时再读取完整的聊天记录。 */
export function MergedRecordCard({
  summary,
  onOpen,
}: {
  summary?: MergedSummary;
  onOpen: () => void;
}) {
  return (
    <button type="button" className="imMergedCard" onClick={onOpen} aria-label="查看聊天记录">
      <strong>聊天记录</strong>
      <div className="imMergedPreview">
        {summary?.preview.map((item, index) => (
          <div key={index}>
            <span>{item.senderName}：</span>
            {item.text}
          </div>
        ))}
      </div>
      <div className="imMergedCardFooter">
        <span>共 {summary?.count ?? 0} 条消息</span>
        <RightOutlined />
      </div>
    </button>
  );
}

/**
 * 点击合并记录卡片后通过卡片所属会话权限加载快照。
 * 图片使用本卡片中的独立授权地址，公开资料仍走平台原有的阅读入口。
 */
export function MergedRecordDetail({
  messageId,
  onClose,
  onShare,
}: {
  messageId: number;
  onClose: () => void;
  onShare: (kind: "DOCUMENT" | "POST", id: number) => void;
}) {
  const [items, setItems] = useState<MergedItem[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState("");
  const [imageOpen, setImageOpen] = useState(false);

  useEffect(() => {
    let alive = true;
    api<MergedItem[]>(`/im/merged-messages/${messageId}`)
      .then((result) => {
        if (alive) setItems(result);
      })
      .catch((e) => {
        if (alive) setError((e as Error).message);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [messageId]);

  return (
    <Modal open title="聊天记录" onCancel={onClose} keyboard={!imageOpen} footer={null} width={600}>
      {loading ? (
        <div className="imMergedLoading">
          <Spin />
        </div>
      ) : error ? (
        <Alert type="error" message={error} />
      ) : (
        <>
          <Text type="secondary">共 {items.length} 条消息</Text>
          <Image.PreviewGroup preview={{ onVisibleChange: setImageOpen }}>
            <div className="imMergedDetail">
              {items.map((item) => (
                <article key={item.position} className="imMergedDetailRow">
                  {/* 每次打开记录都读取原发送者当前的头像；旧记录无法关联时显示姓名首字。 */}
                  <Avatar size={36} src={item.senderAvatar || undefined}>
                    {Array.from(item.senderName)[0]}
                  </Avatar>
                  <div className="imMergedDetailContent">
                    <div className="imMergedDetailMeta">
                      <Text strong>{item.senderName}</Text>
                      <Text type="secondary">{chatTime(item.sentAt)}</Text>
                    </div>
                    {item.kind === "TEXT" ? (
                      <span className="imText">{item.text}</span>
                    ) : item.kind === "IMAGE" && item.imageUrl ? (
                      <Image
                        src={item.imageUrl}
                        alt={`记录图片 ${item.position}`}
                        className="imMergedImage"
                      />
                    ) : item.share && (item.kind === "DOCUMENT" || item.kind === "POST") ? (
                      <Button
                        icon={<FileTextOutlined />}
                        className="imShare"
                        onClick={() => onShare(item.kind as "DOCUMENT" | "POST", item.share!.id)}
                      >
                        {item.share.title}
                      </Button>
                    ) : (
                      <Text type="secondary">该分享已不可访问</Text>
                    )}
                  </div>
                </article>
              ))}
            </div>
          </Image.PreviewGroup>
        </>
      )}
    </Modal>
  );
}
