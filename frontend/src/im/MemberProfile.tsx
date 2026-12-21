import { Avatar, Modal, Space, Tag, Typography } from "antd";
import FriendActions from "./FriendActions";
import type { Member } from "./types";

const { Title, Text } = Typography;

/** 群消息及成员列表共用可点击头像，键盘用户也可以打开成员资料。 */
export function MemberAvatarButton({
  member,
  size,
  onClick,
}: {
  member: Member;
  size: number;
  onClick: () => void;
}) {
  return (
    <button
      type="button"
      className="imMemberAvatarButton"
      aria-label={`查看 ${member.name} 的成员资料`}
      onClick={onClick}
    >
      <Avatar size={size} src={member.avatar || undefined}>
        {Array.from(member.name)[0]}
      </Avatar>
    </button>
  );
}

/** 复用既有好友状态机。已有好友直接进入私聊，其他成员可按当前关系发起或处理好友申请。 */
export default function MemberProfile({
  member,
  onClose,
  onChat,
}: {
  member: Member;
  onClose: () => void;
  onChat: () => void;
}) {
  return (
    <Modal title="群成员资料" open onCancel={onClose} footer={null} width={360}>
      <div className="imMemberProfile">
        <Avatar size={70} src={member.avatar || undefined}>
          {Array.from(member.name)[0]}
        </Avatar>
        <Title level={4}>{member.name}</Title>
        <Space>
          <Tag color={member.enabled && member.online ? "green" : "default"}>
            {!member.enabled ? "账号停用" : member.online ? "在线" : "离线"}
          </Tag>
        </Space>
        {member.enabled ? (
          <FriendActions key={member.id} peerId={member.id} onChat={onChat} />
        ) : (
          <Text type="secondary">当前账号暂不可联系。</Text>
        )}
      </div>
    </Modal>
  );
}
