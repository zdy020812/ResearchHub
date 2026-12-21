/** 消息中心共享数据契约。关系状态由 Java 决定，消息序号是服务端分配的稳定游标。 */
export type Member = {
  id: number;
  name: string;
  avatar: string | null;
  enabled: boolean;
  online: boolean;
};
export type Relation = {
  member: Member;
  state: "NONE" | "INCOMING" | "OUTGOING" | "FRIENDS" | "REJECTED" | "CANCELLED" | "REMOVED";
  revision: number;
  requestMessage: string;
  updatedAt: string | null;
  conversationId: number | null;
};
export type Kind = "TEXT" | "IMAGE" | "DOCUMENT" | "POST" | "CALL";
export type Source = { id: number; title: string };
/** 服务端生成的通话结果，用阅读者的实际参与状态区分未接来电与已通话。 */
export type CallSummary = {
  id: number;
  group: boolean;
  connected: boolean;
  durationSeconds: number;
  initiatedByMe: boolean;
  missed: boolean;
  declined: boolean;
  otherDeclined: boolean;
  participantCount: number;
};
export type ChatMessage = {
  id: number;
  seq: number;
  sender_id: number;
  client_key: string;
  kind: Kind;
  created_at: string;
  sender?: Member;
  text?: string;
  imageUrl?: string;
  share?: Source | null;
  call?: CallSummary;
};
/** 群聊使用会话编号定位，群主身份与资料修订号由后端返回。 */
export type Group = {
  id: number;
  ownerId: number;
  name: string;
  remark: string;
  avatar: string | null;
  revision: number;
  memberCount: number;
};
export type GroupMember = Member & { role: "OWNER" | "MEMBER" };
export type GroupDetail = Group & { members: GroupMember[] };
type ConversationBase = {
  id: number;
  canSend: boolean;
  lastSeq: number;
  readSeq: number;
  joinedSeq?: number;
  peerReadSeq: number;
  unread: number;
  pinned: boolean;
  muted: boolean;
  updatedAt: string;
  lastMessage: ChatMessage | null;
};
export type Conversation = ConversationBase &
  ({ type?: "DIRECT"; member: Member } | { type: "GROUP"; group: Group });
export type Overview = { relations: Relation[]; conversations: Conversation[] };
export type Badge = { unread: number; requests: number };

/** 通话时长超过一小时则补充小时部分，列表摘要与聊天气泡使用同一文案。 */
export function callRecordText(call: CallSummary) {
  const total = Math.max(0, Math.floor(call.durationSeconds));
  const parts = [Math.floor(total / 60) % 60, total % 60];
  if (total >= 3600) parts.unshift(Math.floor(total / 3600));
  const duration = parts.map((n) => String(n).padStart(2, "0")).join(":");
  if (call.missed)
    return call.group
      ? `未接群语音来电${call.connected ? " · 通话时长 " + duration : ""}`
      : "未接来电";
  if (call.declined)
    return call.group
      ? `已拒接群语音${call.connected ? " · 通话时长 " + duration : ""}`
      : "已拒接来电";
  if (!call.connected)
    return call.group
      ? "群语音通话 · 无人接听"
      : call.initiatedByMe && call.otherDeclined
        ? "对方已拒接"
        : "语音通话 · 未接通";
  return `${call.group ? "群语音通话" : "语音通话"} · 通话时长 ${duration}`;
}

export function previewText(message: ChatMessage | null) {
  if (!message) return "暂无消息";
  if (message.kind === "TEXT") return message.text || "";
  if (message.kind === "IMAGE") return "[图片]";
  if (message.kind === "CALL") return message.call ? callRecordText(message.call) : "语音通话记录";
  return message.share
    ? `[${message.kind === "DOCUMENT" ? "公开文档" : "社区笔记"}] ${message.share.title}`
    : "[分享已失效]";
}

export const chatTime = (value: string) =>
  new Date(
    value.endsWith("Z") || /[+-]\d\d:\d\d$/.test(value) ? value : value.replace(" ", "T") + "Z",
  ).toLocaleString("zh-CN", {
    timeZone: "Asia/Shanghai",
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  });

export const IM_CHANGED = "researchhub-im-changed";
/** 页面本地操作和实时通知走同一个刷新入口，避免分散地修改各组件的未读数据。 */
export function imChanged() {
  window.dispatchEvent(new Event(IM_CHANGED));
}
