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
export type Kind = "TEXT" | "IMAGE" | "DOCUMENT" | "POST" | "CALL" | "MERGED";
export type Source = { id: number; title: string };
/** 服务端生成的通话结果，用阅读者的实际参与状态区分未接来电与已通话。 */
export type CallMode = "AUDIO" | "VIDEO";

export type CallSummary = {
  hasMinutes?: boolean;
  mode?: CallMode;
  screenShared?: boolean;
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
/** 引用卡片只包含原消息的短摘要，权限失效时仅返回消息编号。 */
export type MessageQuote = {
  id: number;
  senderName?: string;
  kind?: Kind;
  text?: string;
  unavailable?: boolean;
};
/** 卡片摘要与详情分别读取；普通聊天同步只携带前三条摘要。 */
export type MergedSummary = {
  count: number;
  preview: { senderName: string; text: string }[];
};
export type MergedItem = {
  position: number;
  senderName: string;
  senderAvatar?: string | null;
  sentAt: string;
  kind: "TEXT" | "IMAGE" | "DOCUMENT" | "POST";
  text?: string;
  imageUrl?: string;
  share?: Source | null;
};
/** 提及使用 UTF-16 范围，服务端保存目标成员编号，转发普通文字时不会自动生成新的提醒。 */
export type Mention = { userId: number; start: number; end: number };
export type ChatMessage = {
  recording?: boolean;
  id: number;
  seq: number;
  sender_id: number;
  client_key: string;
  kind: Kind;
  created_at: string;
  sender?: Member;
  text?: string;
  mentions?: Mention[];
  imageUrl?: string;
  share?: Source | null;
  call?: CallSummary;
  quote?: MessageQuote;
  forwarded?: boolean;
  recalled?: boolean;
  merged?: MergedSummary;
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
  mentionCount?: number;
  pinned: boolean;
  muted: boolean;
  updatedAt: string;
  lastMessage: ChatMessage | null;
};
export type Conversation = ConversationBase &
  ({ type?: "DIRECT"; member: Member } | { type: "GROUP"; group: Group });
export type Overview = { relations: Relation[]; conversations: Conversation[] };
export type MentionNotice = {
  messageId: number;
  conversationId: number;
  seq: number;
  groupName: string;
  senderName: string;
};
export type Badge = {
  unread: number;
  requests: number;
  mentions?: number;
  mentionNotices?: MentionNotice[];
};

/** 通话时长超过一小时则补充小时部分，列表摘要与聊天气泡使用同一文案。 */
export function callRecordText(call: CallSummary) {
  const medium = call.mode === "VIDEO" ? "视频" : "语音";
  const label = `${call.group ? "群" : ""}${medium}通话`;
  const total = Math.max(0, Math.floor(call.durationSeconds));
  const parts = [Math.floor(total / 60) % 60, total % 60];
  if (total >= 3600) parts.unshift(Math.floor(total / 3600));
  const duration = parts.map((n) => String(n).padStart(2, "0")).join(":");
  if (call.missed)
    return call.group
      ? `未接群${medium}来电${call.connected ? " · 通话时长 " + duration : ""}`
      : call.mode === "VIDEO"
        ? "未接视频来电"
        : "未接来电";
  if (call.declined)
    return call.group
      ? `已拒接群${medium}${call.connected ? " · 通话时长 " + duration : ""}`
      : call.mode === "VIDEO"
        ? "已拒接视频来电"
        : "已拒接来电";
  if (!call.connected)
    return call.group
      ? `${label} · 无人接听`
      : call.initiatedByMe && call.otherDeclined
        ? "对方已拒接"
        : `${label} · 未接通`;
  return `${label} · 通话时长 ${duration}${call.screenShared ? " · 屏幕共享" : ""}`;
}

export function previewText(message: ChatMessage | null) {
  if (!message) return "暂无消息";
  if (message.recalled) return "撤回了一条消息";
  if (message.kind === "TEXT") return message.text || "";
  if (message.kind === "IMAGE") return "[图片]";
  if (message.kind === "MERGED") return `[聊天记录] ${message.merged?.count ?? 0} 条`;
  if (message.kind === "CALL") return message.call ? callRecordText(message.call) : "语音通话记录";
  return message.share
    ? `[${message.kind === "DOCUMENT" ? "公开文档" : "社区笔记"}] ${message.share.title}`
    : "[分享已失效]";
}

/** 服务端的无时区时间按 UTC 解析，显示时间和撤回期限共用同一个转换规则。 */
export const chatEpoch = (value: string) =>
  new Date(
    value.endsWith("Z") || /[+-]\d\d:\d\d$/.test(value) ? value : value.replace(" ", "T") + "Z",
  ).getTime();

export const chatTime = (value: string) =>
  new Date(chatEpoch(value)).toLocaleString("zh-CN", {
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
