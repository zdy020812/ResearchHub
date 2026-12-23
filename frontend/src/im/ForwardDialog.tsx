import { useRef, useState } from "react";
import { Avatar, Empty, Input, Modal, Radio, Typography, message } from "antd";
import { api } from "../api";
import { GroupAvatar } from "./GroupDialogs";
import { imChanged, previewText, type ChatMessage, type Conversation } from "./types";

const { Text } = Typography;

/**
 * 转发对象来自已有且可发送消息的会话。发送时传原消息编号，
 * 服务端核对原会话和目标会话权限，逐条写入或合并为一张记录卡片。
 */
export default function ForwardDialog({
  sourceId,
  merge = false,
  messages,
  conversations,
  onClose,
  onForwarded,
}: {
  sourceId: number;
  merge?: boolean;
  messages: ChatMessage[];
  conversations: Conversation[];
  onClose: () => void;
  onForwarded: (id: number, items: ChatMessage[]) => void;
}) {
  const [query, setQuery] = useState("");
  const [target, setTarget] = useState<number>();
  const [busy, setBusy] = useState(false);
  const busyRef = useRef(false);
  // 同一目标、同一批消息在网络失败后重试时仍使用原客户端标识。
  const keys = useRef(new Map<number, string>());
  const name = (c: Conversation) => (c.type === "GROUP" ? c.group.name : c.member.name);
  const available = conversations.filter((c) => c.canSend);
  const filtered = available.filter((c) =>
    name(c).toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()),
  );

  async function forward() {
    if (busyRef.current || target === undefined || !available.some((c) => c.id === target)) return;
    busyRef.current = true;
    setBusy(true);
    try {
      if (!keys.current.has(target)) keys.current.set(target, crypto.randomUUID());
      const items = await api<ChatMessage[]>(`/im/conversations/${sourceId}/forward`, {
        method: "POST",
        body: JSON.stringify({
          targetConversationId: target,
          messageIds: messages.map((m) => m.id),
          clientKey: keys.current.get(target),
          merge,
        }),
      });
      message.success(merge ? "已合并转发聊天记录" : `已转发 ${items.length} 条消息`);
      imChanged();
      onForwarded(target, items);
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      busyRef.current = false;
      setBusy(false);
    }
  }

  return (
    <Modal
      open
      title={merge ? "合并转发" : "转发消息"}
      onCancel={() => !busy && onClose()}
      onOk={() => void forward()}
      okText={merge ? "合并转发" : `转发 (${messages.length})`}
      confirmLoading={busy}
      okButtonProps={{ disabled: target === undefined || !available.some((c) => c.id === target) }}
      width={480}
    >
      <div className="imForwardPreview">
        <Text type="secondary">
          {merge
            ? `将 ${messages.length} 条消息合并为一张聊天记录`
            : `待转发 ${messages.length} 条消息`}
        </Text>
        {messages.slice(0, 3).map((m) => (
          <div key={m.id}>{previewText(m)}</div>
        ))}
        {messages.length > 3 && <Text type="secondary">还有 {messages.length - 3} 条消息</Text>}
      </div>
      <Input.Search
        aria-label="搜索转发会话"
        value={query}
        onChange={(event) => setQuery(event.target.value)}
        placeholder="搜索好友或群聊"
        allowClear
      />
      <Radio.Group
        className="imForwardContacts"
        value={target}
        disabled={busy}
        onChange={(event) => setTarget(event.target.value)}
      >
        {filtered.map((c) => (
          <Radio key={c.id} value={c.id} className="imForwardContact">
            {c.type === "GROUP" ? (
              <GroupAvatar group={c.group} size={36} />
            ) : (
              <Avatar size={36} src={c.member.avatar || undefined}>
                {Array.from(c.member.name)[0]}
              </Avatar>
            )}
            <Text className="imForwardName">{name(c)}</Text>
          </Radio>
        ))}
      </Radio.Group>
      {!filtered.length && (
        <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无匹配会话" />
      )}
    </Modal>
  );
}
