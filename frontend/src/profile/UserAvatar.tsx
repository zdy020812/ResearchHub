/**
 * 统一用户头像展示。已有图片时显示图片，否则使用展示名的首字符作为默认头像。
 * 该组件只展示数据，不承担修改用户资料的请求。
 */
import { Avatar } from "antd";
import { displayName, type User } from "../api";

/**
 * 渲染UserAvatar组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function UserAvatar({
  user,
  size = 32,
}: {
  user: Pick<User, "nickname" | "email" | "avatar">;
  size?: number;
}) {
  return (
    <Avatar
      className="userAvatar"
      size={size}
      src={user.avatar || undefined}
      alt={`${displayName(user)}的头像`}
    >
      {Array.from(displayName(user))[0]?.toUpperCase()}
    </Avatar>
  );
}
