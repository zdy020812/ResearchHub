import { Button, Input, Modal, Space, message } from "antd";
import { MessageOutlined, UserAddOutlined } from "@ant-design/icons";
import { useEffect, useId, useState } from "react";
import { useNavigate } from "react-router-dom";
import { api } from "../api";
import { imChanged, IM_CHANGED, type Relation } from "./types";

/** 社区成员弹窗与消息中心复用好友操作。每次操作都由 Java 校验关系及修订号。 */
export default function FriendActions({
  peerId,
  initial,
  onUpdated,
  onChat,
}: {
  peerId: number;
  initial?: Relation;
  onUpdated?: () => void;
  onChat?: () => void;
}) {
  const [relation, setRelation] = useState<Relation>();
  const [requestOpen, setRequestOpen] = useState(false);
  const [verification, setVerification] = useState("");
  const [busy, setBusy] = useState(false);
  const navigate = useNavigate();
  const verificationCountId = useId();
  // 搜索结果自带关系信息；社区弹窗没有附带时单独查询，避免调整社区原有接口。
  useEffect(() => {
    if (initial) {
      setRelation(initial);
      return;
    }
    let alive = true;
    const load = () =>
      void api<Relation>(`/im/friends/${peerId}`)
        .then((r) => {
          if (alive) setRelation(r);
        })
        .catch(() => {});
    setRelation(undefined);
    load();
    window.addEventListener(IM_CHANGED, load);
    return () => {
      alive = false;
      window.removeEventListener(IM_CHANGED, load);
    };
  }, [peerId, initial]);

  /** 好友操作使用服务端返回的新状态，发生并发冲突时立即重新读取关系。 */
  async function mutate(path: string, method: string, body?: object) {
    setBusy(true);
    try {
      const result = await api<Relation>(`/im/friends/${peerId}${path}`, {
        method,
        ...(body === undefined ? {} : { body: JSON.stringify(body) }),
      });
      setRelation(result);
      setRequestOpen(false);
      imChanged();
      onUpdated?.();
      return result;
    } catch (e) {
      message.error((e as Error).message);
      void api<Relation>(`/im/friends/${peerId}`)
        .then(setRelation)
        .catch(() => {});
    } finally {
      setBusy(false);
    }
  }

  if (!relation || !relation.member.enabled) return null;
  // 将成员编号写入路由，消息中心根据当前好友关系定位会话。
  function chat() {
    onChat?.();
    navigate(`/messages?peer=${peerId}`);
  }
  const state = relation.state;
  return (
    <>
      <Space wrap>
        {state === "FRIENDS" ? (
          <Button type="primary" icon={<MessageOutlined />} onClick={chat}>
            发送消息
          </Button>
        ) : state === "OUTGOING" ? (
          <>
            <Button disabled>等待通过</Button>
            <Button
              type="link"
              loading={busy}
              onClick={() => mutate(`?revision=${relation.revision}`, "DELETE")}
            >
              撤回
            </Button>
          </>
        ) : state === "INCOMING" ? (
          <>
            <Button
              type="primary"
              loading={busy}
              onClick={() =>
                mutate("/respond", "POST", { accept: true, revision: relation.revision })
              }
            >
              接受申请
            </Button>
            <Button
              loading={busy}
              onClick={() =>
                mutate("/respond", "POST", { accept: false, revision: relation.revision })
              }
            >
              拒绝
            </Button>
          </>
        ) : (
          <Button
            icon={<UserAddOutlined />}
            onClick={() => {
              setVerification("");
              setRequestOpen(true);
            }}
          >
            添加好友
          </Button>
        )}
      </Space>
      <Modal
        title={`添加好友 · ${relation.member.name}`}
        open={requestOpen}
        onCancel={() => setRequestOpen(false)}
        okText="发送申请"
        confirmLoading={busy}
        onOk={() => mutate("/request", "POST", { message: verification })}
      >
        {/* 字数提示独立占据一行，确保输入框、计数与 Modal 底部按钮在窄屏同样保留间距。 */}
        <div className="imFriendRequestField">
          <Input.TextArea
            aria-label="好友验证消息"
            aria-describedby={verificationCountId}
            rows={3}
            maxLength={200}
            value={verification}
            onChange={(e) => setVerification(e.target.value)}
            placeholder="填写验证消息（可选）"
          />
          <span id={verificationCountId} className="imFriendRequestCount">
            {verification.length} / 200
          </span>
        </div>
      </Modal>
    </>
  );
}
