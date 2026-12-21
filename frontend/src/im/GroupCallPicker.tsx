import { useEffect, useState } from "react";
import {
  Avatar,
  Button,
  Checkbox,
  Empty,
  Input,
  Modal,
  Spin,
  Tag,
  Typography,
  message,
} from "antd";
import { api } from "../api";
import type { CallMode, GroupDetail } from "./types";

const { Text } = Typography;

/** 发起或进行群通话时选择受邀成员。名单来自群资料接口，已接听及仍在响铃的成员由调用方排除，最终权限由后端再次检查。 */
export default function GroupCallPicker({
  groupId,
  userId,
  onClose,
  onStart,
  mode = "start",
  callMode = "AUDIO",
  excludedIds = [],
  confirming = false,
}: {
  groupId: number;
  userId: number;
  onClose: () => void;
  onStart: (memberIds: number[]) => void;
  mode?: "start" | "invite";
  callMode?: CallMode;
  excludedIds?: number[];
  confirming?: boolean;
}) {
  const [group, setGroup] = useState<GroupDetail>();
  const [loading, setLoading] = useState(true);
  const [selected, setSelected] = useState<number[]>([]);
  const [query, setQuery] = useState("");

  useEffect(() => {
    let active = true;
    api<GroupDetail>(`/im/groups/${groupId}`)
      .then((result) => {
        if (active) setGroup(result);
      })
      .catch((e) => {
        if (active) message.error((e as Error).message);
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [groupId]);

  const candidates =
    group?.members.filter((m) => m.id !== userId && m.enabled && !excludedIds.includes(m.id)) || [];
  const chosen = selected.filter((id) => candidates.some((m) => m.id === id));
  const filtered = candidates.filter((m) =>
    m.name.toLocaleLowerCase().includes(query.trim().toLocaleLowerCase()),
  );
  const all = candidates.length > 0 && chosen.length === candidates.length;
  function toggle(id: number) {
    setSelected((old) => (old.includes(id) ? old.filter((value) => value !== id) : [...old, id]));
  }

  return (
    <Modal
      title={
        mode === "invite"
          ? "邀请群成员加入通话"
          : callMode === "VIDEO"
            ? "选择群视频通话成员"
            : "选择群通话成员"
      }
      zIndex={mode === "invite" ? 1300 : undefined}
      open
      onCancel={onClose}
      width={460}
      footer={[
        <Button key="cancel" onClick={onClose}>
          取消
        </Button>,
        <Button
          key="start"
          type="primary"
          disabled={!chosen.length || loading}
          loading={confirming}
          onClick={() => onStart(chosen)}
        >
          {mode === "invite" ? "邀请加入" : "发起通话"}（{chosen.length}人）
        </Button>,
      ]}
    >
      {loading ? (
        <div className="imVoiceSelectLoading">
          <Spin />
        </div>
      ) : group ? (
        <div className="imVoiceSelect">
          <Text type="secondary">
            {mode === "invite"
              ? "选择尚未加入或可以再次邀请的群成员。"
              : `选择本次参与${callMode === "VIDEO" ? "视频" : "语音"}通话的群成员，只有被选中的成员会收到来电。`}
          </Text>
          <Input.Search
            aria-label="搜索群通话成员"
            placeholder="搜索群成员"
            value={query}
            onChange={(e) => setQuery(e.target.value)}
            allowClear
          />
          <div className="imVoiceSelectSummary">
            <Checkbox
              checked={all}
              indeterminate={chosen.length > 0 && !all}
              onChange={(e) =>
                setSelected(e.target.checked ? candidates.map((member) => member.id) : [])
              }
            >
              全选
            </Checkbox>
            <Text type="secondary">
              已选 {chosen.length} / {candidates.length} 人
            </Text>
          </div>
          <div className="imVoiceSelectList">
            {filtered.length ? (
              filtered.map((member) => (
                <div
                  className={`imVoiceSelectRow${selected.includes(member.id) ? " imVoiceSelectRowChecked" : ""}`}
                  key={member.id}
                  onClick={() => toggle(member.id)}
                >
                  <Checkbox
                    aria-label={member.name}
                    checked={selected.includes(member.id)}
                    onChange={() => toggle(member.id)}
                    onClick={(event) => event.stopPropagation()}
                  />
                  <Avatar size={38} src={member.avatar || undefined}>
                    {Array.from(member.name)[0]}
                  </Avatar>
                  <Text strong className="imVoiceSelectName">
                    {member.name}
                  </Text>
                  <Tag color={member.online ? "green" : "default"}>
                    {member.online ? "在线" : "离线"}
                  </Tag>
                </div>
              ))
            ) : (
              <Empty
                image={Empty.PRESENTED_IMAGE_SIMPLE}
                description={candidates.length ? "未找到匹配的群成员" : "暂无可邀请的群成员"}
              />
            )}
          </div>
          {mode === "start" && <Text type="secondary">发起者将自动加入通话。</Text>}
        </div>
      ) : (
        <Empty description="无法获取群成员列表" />
      )}
    </Modal>
  );
}
