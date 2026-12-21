import { useEffect, useRef, useState } from "react";
import {
  Avatar,
  Button,
  Drawer,
  Empty,
  Form,
  Input,
  Modal,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from "antd";
import { TeamOutlined, PictureOutlined, UserAddOutlined } from "@ant-design/icons";
import { api } from "../api";
import { MemberAvatarButton } from "./MemberProfile";
import { IM_CHANGED, imChanged, type Group, type GroupDetail, type Relation } from "./types";

const { Text, Title, Paragraph } = Typography;

/** 复用现有好友列表，仅列出自己仍可邀请的好友。已在群内的成员自动过滤。 */
function friendOptions(friends: Relation[], excluded: number[] = []) {
  return friends
    .filter((friend) => friend.member.enabled && !excluded.includes(friend.member.id))
    .map((friend) => ({ value: friend.member.id, label: friend.member.name }));
}

export function GroupAvatar({ group, size = 38 }: { group: Group; size?: number }) {
  return (
    <Avatar
      size={size}
      src={group.avatar || undefined}
      icon={<TeamOutlined />}
      style={{ backgroundColor: group.avatar ? undefined : "#dbe6f6", color: "#365c90" }}
    />
  );
}

/** 创建群聊时可以先选好友，也可以先创建再邀请。clientKey 在弹窗生命周期内保持稳定。 */
export function CreateGroupDialog({
  friends,
  onClose,
  onCreated,
}: {
  friends: Relation[];
  onClose: () => void;
  onCreated: (id: number) => void;
}) {
  const [name, setName] = useState("");
  const [remark, setRemark] = useState("");
  const [members, setMembers] = useState<number[]>([]);
  const [busy, setBusy] = useState(false);
  const key = useRef(crypto.randomUUID());

  async function create() {
    if (!name.trim()) return;
    setBusy(true);
    try {
      const group = await api<GroupDetail>("/im/groups", {
        method: "POST",
        body: JSON.stringify({ clientKey: key.current, name, remark, memberIds: members }),
      });
      message.success("群聊已创建");
      imChanged();
      onCreated(group.id);
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }

  return (
    <Modal
      title="创建群聊"
      open
      onCancel={onClose}
      onOk={create}
      okText="创建群聊"
      confirmLoading={busy}
      okButtonProps={{ disabled: !name.trim() }}
      width={520}
    >
      <Form layout="vertical">
        <Form.Item label="群名称" required>
          <Input
            aria-label="群名称"
            value={name}
            onChange={(e) => setName(e.target.value)}
            maxLength={80}
            placeholder="如 GUI Grounding 研究小组"
          />
        </Form.Item>
        <Form.Item label="群备注">
          <Input.TextArea
            aria-label="群备注"
            value={remark}
            onChange={(e) => setRemark(e.target.value)}
            maxLength={500}
            rows={3}
            showCount
            placeholder="群聊用途、研究方向或组内说明"
          />
        </Form.Item>
        <Form.Item label="邀请好友">
          <Select
            aria-label="邀请好友"
            mode="multiple"
            virtual={false}
            placement="topLeft"
            value={members}
            onChange={setMembers}
            options={friendOptions(friends)}
            optionFilterProp="label"
            placeholder="选择好友，也可以稍后邀请"
            style={{ width: "100%" }}
          />
        </Form.Item>
      </Form>
    </Modal>
  );
}

/**
 * 群资料抽屉。允许所有群成员查看资料和邀请好友，群主才能看到编辑、头像更新、
 * 移除成员与转让群主入口。最终权限仍由 Java 服务层校验。
 */
export function GroupSettings({
  id,
  userId,
  friends,
  onClose,
  onLeave,
  onMemberClick,
}: {
  id: number;
  userId: number;
  friends: Relation[];
  onClose: () => void;
  onLeave: () => void;
  onMemberClick: (member: GroupDetail["members"][number]) => void;
}) {
  const [detail, setDetail] = useState<GroupDetail>();
  const [loading, setLoading] = useState(true);
  const [busy, setBusy] = useState(false);
  const [selected, setSelected] = useState<number[]>([]);
  const [editing, setEditing] = useState(false);
  const [name, setName] = useState("");
  const [remark, setRemark] = useState("");
  const [editRevision, setEditRevision] = useState(0);
  const [error, setError] = useState("");
  const fileInput = useRef<HTMLInputElement>(null);

  // 群资料和成员列表随 WebSocket 刷新，但用户正在编辑的输入框保留本地草稿。
  useEffect(() => {
    let alive = true;
    let version = 0;
    async function load() {
      const request = ++version;
      try {
        const data = await api<GroupDetail>(`/im/groups/${id}`);
        if (alive && request === version) {
          setDetail(data);
          setError("");
        }
      } catch (e) {
        if (alive && request === version) setError((e as Error).message);
      } finally {
        if (alive && request === version) setLoading(false);
      }
    }
    void load();
    window.addEventListener(IM_CHANGED, load);
    return () => {
      alive = false;
      window.removeEventListener(IM_CHANGED, load);
    };
  }, [id]);

  /** 保存成功时使用后端的新群资料，并通知会话列表同步。 */
  async function mutate(path: string, method: string, body?: object | FormData) {
    setBusy(true);
    try {
      const updated = await api<GroupDetail>(`/im/groups/${id}${path}`, {
        method,
        ...(body === undefined
          ? {}
          : { body: body instanceof FormData ? body : JSON.stringify(body) }),
      });
      setDetail(updated);
      imChanged();
      return true;
    } catch (e) {
      message.error((e as Error).message);
      imChanged();
      return false;
    } finally {
      setBusy(false);
    }
  }

  function edit() {
    if (!detail) return;
    setName(detail.name);
    setRemark(detail.remark);
    setEditRevision(detail.revision);
    setEditing(true);
  }

  async function save() {
    if (!name.trim()) return;
    if (await mutate("", "PUT", { name, remark, revision: editRevision })) {
      message.success("群资料已更新");
      setEditing(false);
    }
  }

  async function upload(file: File) {
    if (!detail) return;
    if (file.size > 10 * 1024 * 1024 || !["image/png", "image/jpeg"].includes(file.type)) {
      message.error("请上传10MB以内的 PNG 或 JPEG 图片");
      return;
    }
    const form = new FormData();
    form.append("file", file);
    form.append("revision", String(detail.revision));
    if (await mutate("/avatar", "POST", form)) message.success("群头像已更新");
  }

  async function invite() {
    if (selected.length && (await mutate("/members", "POST", { memberIds: selected }))) {
      setSelected([]);
      message.success("已邀请好友入群");
    }
  }

  const owner = detail?.ownerId === userId;
  const inviteOptions = friendOptions(friends, detail?.members.map((m) => m.id) || []);
  return (
    <Drawer title="群聊设置" open onClose={onClose} width="min(100%, 460px)">
      {loading ? (
        <Spin />
      ) : error ? (
        <Empty description={error} />
      ) : (
        detail && (
          <div className="imGroupSettings">
            <div className="imGroupProfile">
              <GroupAvatar group={detail} size={72} />
              <div>
                <Title level={4}>{detail.name}</Title>
                <Space wrap>
                  <Tag>{detail.memberCount} 位成员</Tag>
                  <Tag color={owner ? "blue" : "default"}>{owner ? "我是群主" : "群成员"}</Tag>
                </Space>
              </div>
            </div>
            <div>
              <Text strong>群备注</Text>
              <Paragraph className="imGroupRemark" type="secondary">
                {detail.remark || "暂无群备注"}
              </Paragraph>
            </div>
            {owner && (
              <Space wrap>
                <Button onClick={edit} disabled={busy}>
                  编辑群资料
                </Button>
                <Button
                  icon={<PictureOutlined />}
                  onClick={() => fileInput.current?.click()}
                  loading={busy}
                >
                  更换群头像
                </Button>
                <input
                  type="file"
                  ref={fileInput}
                  hidden
                  accept="image/png,image/jpeg"
                  aria-label="群头像文件"
                  onChange={(e) => {
                    const file = e.target.files?.[0];
                    e.target.value = "";
                    if (file) void upload(file);
                  }}
                />
              </Space>
            )}
            <div className="imGroupInvite">
              <Title level={5}>邀请好友</Title>
              <Select
                aria-label="邀请好友入群"
                mode="multiple"
                virtual={false}
                placement="topLeft"
                value={selected}
                onChange={setSelected}
                options={inviteOptions}
                optionFilterProp="label"
                placeholder="选择尚未入群的好友"
                style={{ width: "100%" }}
              />
              <Button
                type="primary"
                icon={<UserAddOutlined />}
                disabled={!selected.length}
                loading={busy}
                onClick={invite}
              >
                邀请入群
              </Button>
            </div>
            <div>
              <Title level={5}>群成员（{detail.members.length}）</Title>
              <div className="imGroupMembers">
                {detail.members.map((member) => (
                  <div className="imGroupMember" key={member.id}>
                    {member.id === userId ? (
                      <Avatar size={36} src={member.avatar || undefined}>
                        {Array.from(member.name)[0]}
                      </Avatar>
                    ) : (
                      <MemberAvatarButton
                        member={member}
                        size={36}
                        onClick={() => onMemberClick(member)}
                      />
                    )}
                    <div className="imGroupMemberName">
                      <Text strong>{member.name}</Text>
                      <Space size={4} wrap>
                        {member.role === "OWNER" && <Tag color="blue">群主</Tag>}
                        {member.id === userId && <Tag>我</Tag>}
                        {!member.enabled && <Tag>账号停用</Tag>}
                      </Space>
                    </div>
                    {owner && member.id !== userId && (
                      <Space size={0} wrap>
                        {member.enabled && (
                          <Button
                            type="link"
                            size="small"
                            disabled={busy}
                            onClick={() =>
                              Modal.confirm({
                                title: `将群主转让给 ${member.name}？`,
                                content: "转让后将由对方负责群资料和成员管理。",
                                onOk: () =>
                                  mutate("/owner", "PUT", {
                                    memberId: member.id,
                                    revision: detail.revision,
                                  }),
                              })
                            }
                          >
                            转让
                          </Button>
                        )}
                        <Button
                          type="link"
                          danger
                          size="small"
                          disabled={busy}
                          onClick={() =>
                            Modal.confirm({
                              title: `移除群成员 ${member.name}？`,
                              content: "该成员将失去当前群聊天记录的访问权限。",
                              okText: "移除",
                              onOk: () => mutate(`/members/${member.id}`, "DELETE"),
                            })
                          }
                        >
                          移除
                        </Button>
                      </Space>
                    )}
                  </div>
                ))}
              </div>
            </div>
            {!owner && (
              <Button
                danger
                block
                disabled={busy}
                onClick={() =>
                  Modal.confirm({
                    title: "退出群聊？",
                    content: "退出后将无法继续查看当前群聊。",
                    okText: "退出群聊",
                    onOk: async () => {
                      try {
                        await api(`/im/groups/${id}/leave`, { method: "POST" });
                        imChanged();
                        onLeave();
                      } catch (e) {
                        message.error((e as Error).message);
                      }
                    },
                  })
                }
              >
                退出群聊
              </Button>
            )}
          </div>
        )
      )}
      <Modal
        title="编辑群资料"
        open={editing && owner}
        onCancel={() => setEditing(false)}
        onOk={save}
        okText="保存"
        confirmLoading={busy}
        okButtonProps={{ disabled: !name.trim() }}
      >
        <Form layout="vertical">
          <Form.Item label="群名称" required>
            <Input
              aria-label="编辑群名称"
              value={name}
              onChange={(e) => setName(e.target.value)}
              maxLength={80}
            />
          </Form.Item>
          <Form.Item label="群备注">
            <Input.TextArea
              aria-label="编辑群备注"
              value={remark}
              onChange={(e) => setRemark(e.target.value)}
              maxLength={500}
              rows={4}
              showCount
            />
          </Form.Item>
        </Form>
      </Modal>
    </Drawer>
  );
}
