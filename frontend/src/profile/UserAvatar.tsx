import { Avatar } from "antd";
import { displayName, type User } from "../api";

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
