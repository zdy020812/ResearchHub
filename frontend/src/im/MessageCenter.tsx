import { useEffect, useRef, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import {
  Alert,
  Avatar,
  Badge,
  Button,
  Card,
  Checkbox,
  Dropdown,
  Empty,
  Image,
  Input,
  Modal,
  Space,
  Tabs,
  Tag,
  Typography,
  message,
  type MenuProps,
} from "antd";
import {
  FileTextOutlined,
  MessageOutlined,
  PictureOutlined,
  PushpinOutlined,
  ReloadOutlined,
  SearchOutlined,
  SendOutlined,
  SoundOutlined,
  UserAddOutlined,
  TeamOutlined,
  SettingOutlined,
  PhoneOutlined,
  VideoCameraOutlined,
  CopyOutlined,
  RollbackOutlined,
  UndoOutlined,
  DeleteOutlined,
  ExportOutlined,
  MoreOutlined,
  CheckSquareOutlined,
  CloseOutlined,
} from "@ant-design/icons";
import { api, type User } from "../api";
import Preview from "../library/Preview";
import FriendActions from "./FriendActions";
import ForwardDialog from "./ForwardDialog";
import { MergedRecordCard, MergedRecordDetail } from "./MergedRecord";
import MentionInput, { MentionText } from "./MentionInput";
import { MeetingMinutesDialog } from "./MeetingMinutes";
import type { TextAreaRef } from "antd/es/input/TextArea";
import { useVoiceCalls } from "./VoiceCalls";
import GroupCallPicker from "./GroupCallPicker";
import MemberProfile, { MemberAvatarButton } from "./MemberProfile";
import { CreateGroupDialog, GroupAvatar, GroupSettings } from "./GroupDialogs";
import {
  chatTime,
  chatEpoch,
  callRecordText,
  type CallMode,
  imChanged,
  IM_CHANGED,
  previewText,
  type ChatMessage,
  type Conversation,
  type Kind,
  type Member,
  type Mention,
  type Overview,
  type Relation,
  type Source,
} from "./types";

const { Title, Text } = Typography;
const blank: Overview = { relations: [], conversations: [] };
type Pending = {
  key: string;
  conversation: number;
  kind: Kind;
  body: string;
  file?: File;
  quoteId?: number;
  mentions?: Mention[];
  state: "sending" | "failed";
};
const pageSize = 50;

/** 合并按游标分页、实时通知同步和发送确认获得的消息。以 seq 去重并恢复顺序。 */
function mergeMessages(current: ChatMessage[], incoming: ChatMessage[]) {
  return Array.from(new Map([...current, ...incoming].map((m) => [m.seq, m])).values()).sort(
    (a, b) => a.seq - b.seq,
  );
}

/** 双栏即时通讯页面，左侧为会话与好友申请，右侧为聊天、搜索、图片和公开资料分享。 */
export default function MessageCenter({ user, connected }: { user: User; connected: boolean }) {
  const navigate = useNavigate();
  const voice = useVoiceCalls();
  const [params, setParams] = useSearchParams();
  const peer = Number(params.get("peer")) || undefined;
  const groupId = Number(params.get("group")) || undefined;
  const [overview, setOverview] = useState<Overview>(blank);
  const [error, setError] = useState("");
  const [tab, setTab] = useState("recent");
  const [memberSearch, setMemberSearch] = useState<Relation[]>([]);
  const [searchOpen, setSearchOpen] = useState(false);
  const [createGroupOpen, setCreateGroupOpen] = useState(false);
  const [settingsGroup, setSettingsGroup] = useState<number>();
  const [callPicker, setCallPicker] = useState<{ id: number; mode: CallMode }>();
  const [memberProfile, setMemberProfile] = useState<Member>();
  const [searchingMembers, setSearchingMembers] = useState(false);
  const [list, setList] = useState<ChatMessage[]>([]);
  const [loading, setLoading] = useState(false);
  const [olderBusy, setOlderBusy] = useState(false);
  const [hasOlder, setHasOlder] = useState(false);
  const [draft, setDraft] = useState("");
  const [draftMentions, setDraftMentions] = useState<Mention[]>([]);
  const [pending, setPending] = useState<Pending[]>([]);
  const [searchInput, setSearchInput] = useState("");
  const [historySearch, setHistorySearch] = useState<string>();
  const [searchResults, setSearchResults] = useState<ChatMessage[]>([]);
  const [searchOlder, setSearchOlder] = useState(false);
  const [shareKind, setShareKind] = useState<"DOCUMENT" | "POST">();
  const [shareItems, setShareItems] = useState<Source[]>([]);
  const [shareBusy, setShareBusy] = useState(false);
  const [previewDoc, setPreviewDoc] = useState<number>();
  const [quoteTo, setQuoteTo] = useState<ChatMessage>();
  // 请求返回时可能已经开始填写其他内容，以当前编辑状态判断是否需要确认替换草稿。
  const editorRef = useRef({ draft, quoteTo });
  editorRef.current = { draft, quoteTo };
  const reeditAttempt = useRef(0);
  // undefined 表示普通聊天；空 Map 表示已进入多选，但暂未勾选消息。
  const [selection, setSelection] = useState<Map<number, ChatMessage>>();
  const [forwarding, setForwarding] = useState<{
    sourceId: number;
    messages: ChatMessage[];
    merge: boolean;
  }>();
  const [mergedDetailId, setMergedDetailId] = useState<number>();
  const [meetingDetailId, setMeetingDetailId] = useState<number>();
  const hidden = useRef(new Set<number>());
  // 记录已撤回的编号，避免迟到的发送确认和历史分页恢复原正文。
  const recalled = useRef(new Set<number>());
  const [recallClock, setRecallClock] = useState(Date.now);

  // 只在下一条消息到达撤回期限时触发刷新，避免每秒重新渲染聊天与正在打开的菜单。
  useEffect(() => {
    const now = Date.now();
    const deadlines = [...list, ...searchResults]
      .filter((item) => item.sender_id === user.id && !item.recalled && item.kind !== "CALL")
      .map((item) => chatEpoch(item.created_at) + 120_000)
      .filter((deadline) => deadline > now);
    if (!deadlines.length) return;
    const timer = window.setTimeout(
      () => setRecallClock(Date.now()),
      Math.min(...deadlines) - now + 5,
    );
    return () => window.clearTimeout(timer);
  }, [list, searchResults, recallClock, user.id]);
  const messageInput = useRef<TextAreaRef>(null);
  const history = useRef<HTMLDivElement>(null);
  const fileInput = useRef<HTMLInputElement>(null);
  const syncCurrent = useRef<() => void>(() => {});
  const currentId = useRef<number>();
  const cursor = useRef(0);
  const active = overview.conversations.find((c) =>
    c.type === "GROUP" ? c.id === groupId : c.member.id === peer,
  );
  const activeId = active?.id;
  const conversationCall = voice.calls.find(
    (call) => call.conversationId === activeId && call.status === "OPEN",
  );
  const joinedSeq = active?.joinedSeq || 0;
  currentId.current = activeId;
  const activeRef = useRef(active);
  activeRef.current = active;
  const searchRef = useRef(historySearch);
  searchRef.current = historySearch;

  // 全局连接在页面切换时仍保持在线；当前页面按通知与定时补偿刷新会话列表。
  useEffect(() => {
    let alive = true;
    let inFlight = false;
    let rerun = false;
    async function refresh() {
      if (inFlight) {
        rerun = true;
        return;
      }
      inFlight = true;
      try {
        const result = await api<Overview>("/im/overview");
        if (alive) {
          setOverview(result);
          setError("");
        }
      } catch (e) {
        if (alive) setError((e as Error).message);
      } finally {
        inFlight = false;
        if (alive && rerun) {
          rerun = false;
          void refresh();
        }
      }
    }
    void refresh();
    window.addEventListener(IM_CHANGED, refresh);
    return () => {
      alive = false;
      window.removeEventListener(IM_CHANGED, refresh);
    };
  }, []);

  function scrollBottom() {
    requestAnimationFrame(() => {
      if (history.current) history.current.scrollTop = history.current.scrollHeight;
    });
  }

  /** 已删除的记录仅对本人隐藏，撤回的记录保留提示；旧响应也必须经过状态检查。 */
  function visibleMessages(messages: ChatMessage[]) {
    return messages
      .filter((item) => !hidden.current.has(item.id))
      .map((item) => {
        if (item.recalled || recalled.current.has(item.id)) {
          const { id, seq, sender_id, client_key, kind, created_at, sender } = item;
          return { id, seq, sender_id, client_key, kind, created_at, sender, recalled: true };
        }
        if (
          item.quote &&
          (hidden.current.has(item.quote.id) || recalled.current.has(item.quote.id))
        )
          return { ...item, quote: { id: item.quote.id, unavailable: true } };
        return item;
      });
  }

  /** 旧消息状态变化会影响正文、搜索结果、引用草稿及正在打开的记录详情。 */
  function applyChanges(deleted: number[], withdrawn: number[]) {
    const newHidden = deleted.filter((id) => !hidden.current.has(id));
    const newRecalled = withdrawn.filter((id) => !recalled.current.has(id));
    if (!newHidden.length && !newRecalled.length) return;
    newHidden.forEach((id) => hidden.current.add(id));
    newRecalled.forEach((id) => recalled.current.add(id));
    const unavailable = (id: number) => hidden.current.has(id) || recalled.current.has(id);
    setList((old) => visibleMessages(old));
    setSearchResults((old) => visibleMessages(old).filter((item) => !item.recalled));
    setQuoteTo((old) => (old && unavailable(old.id) ? undefined : old));
    setMergedDetailId((old) => (old !== undefined && unavailable(old) ? undefined : old));
    setSelection((old) => old && new Map([...old].filter(([id]) => !unavailable(id))));
    setForwarding((old) => (old?.messages.some((item) => unavailable(item.id)) ? undefined : old));
  }

  // 每次切换会话建立独立请求周期，旧会话的迟到响应不会覆盖当前聊天窗口。
  useEffect(() => {
    setList([]);
    setSettingsGroup(undefined);
    setMemberProfile(undefined);
    setCallPicker(undefined);
    setHasOlder(false);
    setHistorySearch(undefined);
    setSearchInput("");
    setSearchResults([]);
    setDraft("");
    setDraftMentions([]);
    setQuoteTo(undefined);
    reeditAttempt.current += 1;
    setSelection(undefined);
    setForwarding(undefined);
    setMergedDetailId(undefined);
    setMeetingDetailId(undefined);
    hidden.current = new Set<number>();
    recalled.current = new Set<number>();
    cursor.current = 0;
    if (!activeId) {
      syncCurrent.current = () => {};
      setLoading(false);
      return;
    }
    let alive = true;
    let inFlight = false;
    let rerun = false;
    let initialized = false;
    let markedRead = activeRef.current?.readSeq || 0;
    setLoading(true);

    async function sync() {
      if (inFlight) {
        rerun = true;
        return;
      }
      inFlight = true;
      try {
        // 已有消息发生删除或撤回时序号不会改变，先同步状态，再按游标补拉新消息。
        const changes = await api<{ hidden: number[]; recalled: number[] }>(
          `/im/conversations/${activeId}/message-changes`,
        );
        if (!alive) return;
        applyChanges(changes.hidden, changes.recalled);
        if (!initialized) {
          const latest = await api<ChatMessage[]>(
            `/im/conversations/${activeId}/messages?size=${pageSize}`,
          );
          if (!alive) return;
          setList((old) => visibleMessages(mergeMessages(old, latest)));
          setHasOlder(latest.length === pageSize);
          cursor.current = latest.at(-1)?.seq || 0;
          initialized = true;
          scrollBottom();
        } else {
          let more: ChatMessage[];
          let received = false;
          // 按 after 游标补拉，断线期间即使超过一页消息也能恢复。
          do {
            more = await api<ChatMessage[]>(
              `/im/conversations/${activeId}/messages?size=${pageSize}&after=${cursor.current}`,
            );
            if (!alive) return;
            if (more.length) {
              cursor.current = more.at(-1)!.seq;
              received = true;
              const batch = more;
              setList((old) => visibleMessages(mergeMessages(old, batch)));
            }
          } while (more.length === pageSize);
          if (received && !searchRef.current) scrollBottom();
        }
        // 只有当前会话页面处于可见状态时才上报实际已阅读序号。
        if (!document.hidden && !searchRef.current && cursor.current > markedRead) {
          const seq = cursor.current;
          await api(`/im/conversations/${activeId}/read`, {
            method: "POST",
            body: JSON.stringify({ seq }),
          });
          if (alive) {
            markedRead = seq;
            imChanged();
          }
        }
        if (alive) setError("");
      } catch (e) {
        if (alive) setError((e as Error).message);
      } finally {
        inFlight = false;
        if (alive) {
          setLoading(false);
          if (rerun) {
            rerun = false;
            void sync();
          }
        }
      }
    }
    syncCurrent.current = () => void sync();
    const listener = () => void sync();
    window.addEventListener(IM_CHANGED, listener);
    document.addEventListener("visibilitychange", listener);
    void sync();
    return () => {
      alive = false;
      reeditAttempt.current += 1;
      syncCurrent.current = () => {};
      window.removeEventListener(IM_CHANGED, listener);
      document.removeEventListener("visibilitychange", listener);
    };
  }, [activeId, joinedSeq]);

  function select(c: Conversation) {
    setParams(c.type === "GROUP" ? { group: String(c.id) } : { peer: String(c.member.id) });
  }

  /** 向上翻页保留原滚动位置，避免用户阅读旧消息时跳到最新消息。 */
  async function loadOlder() {
    if (!activeId || !list.length) return;
    const id = activeId;
    setOlderBusy(true);
    try {
      const old = await api<ChatMessage[]>(
        `/im/conversations/${id}/messages?size=${pageSize}&before=${list[0].seq}`,
      );
      if (currentId.current !== id) return;
      const container = history.current;
      const height = container?.scrollHeight || 0;
      const top = container?.scrollTop || 0;
      setHasOlder(old.length === pageSize);
      setList((current) => visibleMessages(mergeMessages(current, old)));
      requestAnimationFrame(() => {
        if (container) container.scrollTop = top + container.scrollHeight - height;
      });
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setOlderBusy(false);
    }
  }

  /** 由成员搜索接口返回当前关系，搜索列表复用通用好友操作组件。 */
  async function findMembers(query: string) {
    setSearchingMembers(true);
    try {
      setMemberSearch(await api<Relation[]>(`/im/members?q=${encodeURIComponent(query)}`));
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setSearchingMembers(false);
    }
  }

  /** 先显示发送中的气泡，真正保存结果以服务端返回的消息序号为准。失败可使用原客户端键重试。 */
  async function transmit(item: Pending) {
    setPending((old) => [...old.filter((p) => p.key !== item.key), { ...item, state: "sending" }]);
    try {
      let result: ChatMessage;
      if (item.kind === "IMAGE" && item.file) {
        const form = new FormData();
        form.append("file", item.file);
        form.append("clientKey", item.key);
        if (item.quoteId !== undefined) form.append("quoteId", String(item.quoteId));
        result = await api<ChatMessage>(`/im/conversations/${item.conversation}/images`, {
          method: "POST",
          body: form,
        });
      } else {
        result = await api<ChatMessage>(`/im/conversations/${item.conversation}/messages`, {
          method: "POST",
          body: JSON.stringify({
            clientKey: item.key,
            kind: item.kind,
            body: item.body,
            quoteId: item.quoteId,
            mentions: item.mentions,
          }),
        });
      }
      setPending((old) => old.filter((p) => p.key !== item.key));
      if (currentId.current === item.conversation) {
        setList((old) => visibleMessages(mergeMessages(old, [result])));
        scrollBottom();
      }
      imChanged();
    } catch (e) {
      setPending((old) => old.map((p) => (p.key === item.key ? { ...p, state: "failed" } : p)));
      message.error((e as Error).message);
    }
  }

  function send(kind: Kind, body: string, file?: File, mentions?: Mention[]) {
    if (!active?.canSend || (!body.trim() && kind !== "IMAGE")) return;
    void transmit({
      key: crypto.randomUUID(),
      conversation: active.id,
      kind,
      body,
      file,
      quoteId: quoteTo?.id,
      mentions,
      state: "sending",
    });
    setQuoteTo(undefined);
  }

  function sendText() {
    if (!draft.trim() || !active?.canSend) return;
    const body = draft.trim();
    const leading = draft.length - draft.trimStart().length;
    // 去除首尾空白后，将提及范围换算成实际发送正文的偏移。
    const mentions = draftMentions
      .filter((mention) => mention.start >= leading && mention.end <= leading + body.length)
      .map((mention) => ({
        ...mention,
        start: mention.start - leading,
        end: mention.end - leading,
      }));
    send("TEXT", body, undefined, mentions);
    setDraft("");
    setDraftMentions([]);
  }

  /** 搜索结果独立于普通聊天历史，退出搜索后继续按正常消息游标同步。 */
  async function findHistory(query: string, more = false) {
    if (!activeId) return;
    if (!query.trim()) {
      setSearchInput("");
      setHistorySearch(undefined);
      setSearchResults([]);
      syncCurrent.current();
      return;
    }
    const id = activeId;
    setHistorySearch(query);
    try {
      const prior = more && searchResults[0] ? `&before=${searchResults[0].seq}` : "";
      const rows = await api<ChatMessage[]>(
        `/im/conversations/${id}/messages?search=${encodeURIComponent(query)}&size=${pageSize}${prior}`,
      );
      if (currentId.current !== id) return;
      setSearchResults((old) =>
        visibleMessages(more ? mergeMessages(old, rows) : rows).filter((item) => !item.recalled),
      );
      setSearchOlder(rows.length === pageSize);
    } catch (e) {
      message.error((e as Error).message);
    }
  }

  /** 个人会话设置通过服务端持久化，多设备登录时也能保持一致。 */
  async function preferences(c: Conversation, value: { pinned?: boolean; muted?: boolean }) {
    try {
      await api(`/im/conversations/${c.id}/preferences`, {
        method: "PUT",
        body: JSON.stringify(value),
      });
      imChanged();
    } catch (e) {
      message.error((e as Error).message);
    }
  }

  /** revision 防止旧页面撤回或删除已经重新建立的好友关系。 */
  async function remove(relation: Relation) {
    try {
      await api(`/im/friends/${relation.member.id}?revision=${relation.revision}`, {
        method: "DELETE",
      });
      imChanged();
      message.success("已解除好友关系");
    } catch (e) {
      message.error((e as Error).message);
    }
  }

  /** 分享列表由后端按类型及公开范围查询，发送时服务端仍检查实际可见性。 */
  async function findShare(kind: "DOCUMENT" | "POST", query: string) {
    setShareBusy(true);
    try {
      setShareItems(
        await api<Source[]>(`/im/share-options?kind=${kind}&q=${encodeURIComponent(query)}`),
      );
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setShareBusy(false);
    }
  }

  function openShare(kind: "DOCUMENT" | "POST") {
    setShareKind(kind);
    setShareItems([]);
    void findShare(kind, "");
  }

  const incoming = overview.relations.filter((r) => r.state === "INCOMING");
  const requests = overview.relations.filter((r) => r.state !== "FRIENDS");
  const friends = overview.relations.filter((r) => r.state === "FRIENDS");
  const groups = overview.conversations.filter((c) => c.type === "GROUP");

  function avatar(person: Relation["member"], size = 38) {
    return (
      <Badge dot={person.online} color="green" offset={[-3, size - 6]}>
        <Avatar size={size} src={person.avatar || undefined}>
          {Array.from(person.name)[0]}
        </Avatar>
      </Badge>
    );
  }
  function friendRow(r: Relation, removable = false) {
    return (
      <div className="imFriendRow" key={r.member.id}>
        {avatar(r.member)}
        <div className="imFriendInfo">
          <Text strong>{r.member.name}</Text>
          {!!r.requestMessage && r.state !== "FRIENDS" && (
            <Text type="secondary">{r.requestMessage}</Text>
          )}
          {["REJECTED", "CANCELLED"].includes(r.state) && (
            <Text type="secondary">{r.state === "REJECTED" ? "申请已拒绝" : "已撤回申请"}</Text>
          )}
          {!r.member.enabled && <Text type="secondary">账号已停用</Text>}
        </div>
        <Space wrap size="small">
          <FriendActions
            peerId={r.member.id}
            initial={r}
            onUpdated={() => {
              if (searchOpen) setSearchOpen(false);
            }}
            onChat={() => setSearchOpen(false)}
          />
          {removable && (
            <Button
              type="link"
              danger
              onClick={() =>
                Modal.confirm({
                  title: `删除好友 ${r.member.name}？`,
                  content: "双方已保存的聊天记录仍可阅读。",
                  onOk: () => remove(r),
                })
              }
            >
              删除
            </Button>
          )}
        </Space>
      </div>
    );
  }

  /** 复制单张图片时写入 PNG 到剪贴板；文字和多选使用可读摘要，保留原文字换行。 */
  async function copyMessages(items: ChatMessage[]) {
    if (!items.length) return;
    try {
      if (items.length === 1 && items[0].kind === "IMAGE") {
        const url = items[0].imageUrl;
        if (
          !url ||
          !/^\/api\/im\/images\/\d+$/.test(url) ||
          typeof ClipboardItem === "undefined" ||
          !navigator.clipboard?.write
        ) {
          throw new Error("当前浏览器不支持复制图片");
        }
        // 将 Blob Promise 直接交给 ClipboardItem，兼容需要保留点击授权的浏览器。
        const png = fetch(url, { credentials: "same-origin" }).then((response) => {
          if (!response.ok) throw new Error("图片已无法访问");
          return response.blob();
        });
        await navigator.clipboard.write([new ClipboardItem({ "image/png": png })]);
      } else {
        if (!navigator.clipboard?.writeText) throw new Error("当前浏览器不支持剪贴板复制");
        await navigator.clipboard.writeText(items.map(previewText).join("\n"));
      }
      message.success("已复制");
    } catch (error) {
      message.error((error as Error).message || "复制失败");
    }
  }

  function quoteMessage(item: ChatMessage) {
    if (!active?.canSend) return;
    setQuoteTo(item);
    if (historySearch) void findHistory("");
    requestAnimationFrame(() => messageInput.current?.focus());
  }

  function toggleMessage(item: ChatMessage) {
    setSelection((old) => {
      const next = new Map(old || []);
      if (next.has(item.id)) next.delete(item.id);
      else if (next.size < 50) next.set(item.id, item);
      return next;
    });
  }

  function startForward(items: ChatMessage[], merge = false) {
    if (!activeId || !items.length) return;
    if (items.some((m) => m.kind === "CALL")) {
      message.info("通话记录不支持转发，请取消勾选");
      return;
    }
    if (merge && items.length < 2) return;
    setForwarding({ sourceId: activeId, messages: items, merge });
  }

  /** 删除仅对当前账号生效，并由服务端持久化。其他成员的聊天记录仍可正常读取。 */
  function deleteMessages(items: ChatMessage[]) {
    if (!activeId || !items.length) return;
    const id = activeId;
    const ids = items.map((m) => m.id);
    Modal.confirm({
      title: items.length === 1 ? "删除这条消息？" : `删除选中的 ${items.length} 条消息？`,
      content: "删除后将从你自己的聊天记录中移除。",
      okText: "删除",
      cancelText: "取消",
      okButtonProps: { danger: true },
      onOk: async () => {
        try {
          await api(`/im/conversations/${id}/delete-messages`, {
            method: "POST",
            body: JSON.stringify({ messageIds: ids }),
          });
          if (currentId.current === id) {
            applyChanges(ids, []);
            setSelection(undefined);
          }
          imChanged();
          message.success("消息已删除");
        } catch (error) {
          message.error((error as Error).message);
          throw error;
        }
      },
    });
  }

  /** 前端提供随时间更新的操作入口，最终是否能撤回由服务端进行严格校验。 */
  function canRecall(item: ChatMessage, time: number) {
    return (
      item.sender_id === user.id &&
      !item.recalled &&
      item.kind !== "CALL" &&
      time < chatEpoch(item.created_at) + 120_000
    );
  }

  async function recallMessage(item: ChatMessage) {
    if (!activeId || !canRecall(item, Date.now())) {
      message.info("消息发送已超过2分钟，无法撤回");
      return;
    }
    const id = activeId;
    try {
      await api(`/im/conversations/${id}/messages/${item.id}/recall`, { method: "POST" });
      if (currentId.current === id) applyChanges([], [item.id]);
      imChanged();
      message.success("消息已撤回");
    } catch (error) {
      message.error((error as Error).message);
    }
  }

  /**
   * 发送者主动点击后才请求原文字。撤回提示继续保留，重新编辑只恢复输入框，
   * 用户修改并发送时仍由普通发送流程分配新消息编号和发送时间。
   */
  async function reeditMessage(item: ChatMessage) {
    if (!active?.canSend || !item.recalled || item.kind !== "TEXT" || item.sender_id !== user.id)
      return;
    const id = active.id;
    const attempt = ++reeditAttempt.current;
    // 用户切换会话、删除消息或再次选择其他撤回记录时，忽略失效的异步结果。
    const canFill = () =>
      currentId.current === id &&
      activeRef.current?.canSend &&
      attempt === reeditAttempt.current &&
      !hidden.current.has(item.id);
    try {
      const result = await api<{ text: string; mentions?: Mention[] }>(
        `/im/conversations/${id}/messages/${item.id}/reedit`,
      );
      if (!canFill()) return;
      const focusEditor = () => {
        requestAnimationFrame(() => {
          if (canFill()) messageInput.current?.focus({ cursor: "end" });
        });
      };
      const fill = () => {
        if (!canFill()) return false;
        setDraft(result.text);
        setDraftMentions(result.mentions || []);
        setQuoteTo(undefined);
        setSelection(undefined);
        return true;
      };
      const { draft: currentDraft, quoteTo: currentQuote } = editorRef.current;
      if ((currentDraft && currentDraft !== result.text) || currentQuote) {
        let applied = false;
        Modal.confirm({
          title: "替换当前草稿？",
          content: "重新编辑将原消息填入输入框，替换当前尚未发送的内容。",
          okText: "替换",
          cancelText: "取消",
          onOk: () => {
            applied = fill();
          },
          // 等弹窗关闭并完成焦点恢复后，再将光标放到文字末尾，避免后续输入被弹窗截获。
          afterClose: () => {
            if (applied) focusEditor();
          },
        });
      } else if (fill()) {
        focusEditor();
      }
    } catch (error) {
      if (canFill()) message.error((error as Error).message);
    }
  }

  /** 右键菜单和可见的更多按钮使用同一组操作，手机端也能直接打开。 */
  function actionMenu(item: ChatMessage): MenuProps {
    const items: MenuProps["items"] = item.recalled
      ? []
      : [
          { key: "copy", icon: <CopyOutlined />, label: "复制" },
          { key: "quote", icon: <RollbackOutlined />, label: "引用", disabled: !active?.canSend },
          {
            key: "forward",
            icon: <ExportOutlined />,
            label: "转发",
            disabled: item.kind === "CALL",
          },
          { key: "select", icon: <CheckSquareOutlined />, label: "多选" },
          ...(canRecall(item, Date.now())
            ? [{ key: "recall", icon: <UndoOutlined />, label: "撤回" }]
            : []),
          { type: "divider" },
        ];
    items.push({ key: "delete", icon: <DeleteOutlined />, label: "删除", danger: true });
    return {
      items,
      onClick: ({ key, domEvent }) => {
        domEvent.stopPropagation();
        if (key === "copy") void copyMessages([item]);
        else if (key === "quote") quoteMessage(item);
        else if (key === "forward") startForward([item]);
        else if (key === "select") setSelection(new Map([[item.id, item]]));
        else if (key === "recall") void recallMessage(item);
        else if (key === "delete") deleteMessages([item]);
      },
    };
  }

  function senderName(item: ChatMessage) {
    return item.sender_id === user.id
      ? "我"
      : item.sender?.name || (active?.type !== "GROUP" ? active?.member.name : undefined) || "成员";
  }

  /** 根据消息类型展示文本、受控图片或公开资料卡片，已读状态使用对方的阅读游标。 */
  function bubble(m: ChatMessage) {
    const mine = m.sender_id === user.id;
    // 撤回提示在双方和群成员的历史中占据相同消息位置，且不可再引用或转发。
    if (m.recalled) {
      return (
        <div className="imMessageRow imRecallRow" key={m.seq}>
          <Dropdown menu={actionMenu(m)} trigger={["contextMenu"]} disabled={!!selection}>
            <span className="imRecallNotice">
              {mine ? "你撤回了一条消息" : `${senderName(m)} 撤回了一条消息`}
            </span>
          </Dropdown>
          {/* 只有本人已撤回的文字才有恢复入口，其他成员和非文字消息仅显示撤回提示。 */}
          {mine && m.kind === "TEXT" && active?.canSend && !selection && (
            <Button
              type="link"
              size="small"
              className="imRecallEdit"
              onClick={() => void reeditMessage(m)}
            >
              重新编辑
            </Button>
          )}
          {!selection && (
            <Dropdown menu={actionMenu(m)} trigger={["click"]}>
              <Button
                type="text"
                size="small"
                icon={<MoreOutlined />}
                aria-label={`消息操作 ${m.seq}`}
                className="imMessageMore"
              />
            </Dropdown>
          )}
        </div>
      );
    }
    return (
      <div
        className={`imMessageRow${mine ? " imMessageMine" : ""}${selection ? " imMessageSelecting" : ""}${selection?.has(m.id) ? " imMessageSelected" : ""}`}
        key={m.seq}
      >
        {selection && (
          <Checkbox
            className="imMessageCheckbox"
            aria-label={`选择消息 ${m.seq}`}
            checked={selection.has(m.id)}
            disabled={!selection.has(m.id) && selection.size >= 50}
            onChange={() => toggleMessage(m)}
          />
        )}
        <Text type="secondary" className="imMessageTime">
          {active?.type === "GROUP" && !mine && m.sender && (
            <span className="imGroupSender">
              <MemberAvatarButton
                member={m.sender}
                size={28}
                onClick={() => setMemberProfile(m.sender)}
              />
              {m.sender.name}
            </span>
          )}{" "}
          {chatTime(m.created_at)}
        </Text>
        <div className="imBubbleLine">
          <Dropdown menu={actionMenu(m)} trigger={["contextMenu"]} disabled={!!selection}>
            <div
              className="imBubble"
              onClickCapture={(event) => {
                if (selection) {
                  event.preventDefault();
                  event.stopPropagation();
                  toggleMessage(m);
                }
              }}
            >
              {m.forwarded && m.kind !== "MERGED" && <div className="imForwardLabel">转发消息</div>}
              {m.kind === "TEXT" && m.recording && /^通话录制-[a-f0-9-]{36}\.(webm|mp4|m4a)$/.test(m.text || "") && !m.forwarded ? (
                <a href={`/api/im/recordings/${m.id}`} download={m.text}>下载通话录制（{m.text?.split(".").pop()}）</a>
              ) : m.kind === "TEXT" ? (
                <MentionText text={m.text || ""} mentions={m.mentions} userId={user.id} />
              ) : m.kind === "MERGED" ? (
                <MergedRecordCard summary={m.merged} onOpen={() => setMergedDetailId(m.id)} />
              ) : m.kind === "CALL" ? (
                <div>
                  <span
                    className={`imCallRecord${m.call?.missed || m.call?.declined ? " imCallRecordMissed" : ""}`}
                  >
                    {m.call?.mode === "VIDEO" ? <VideoCameraOutlined /> : <PhoneOutlined />}{" "}
                    {m.call ? callRecordText(m.call) : "通话记录"}
                  </span>
                  {m.call?.hasMinutes && (
                    <Button
                      type="link"
                      size="small"
                      icon={<FileTextOutlined />}
                      onClick={() => setMeetingDetailId(m.call!.id)}
                    >
                      查看会议纪要
                    </Button>
                  )}
                </div>
              ) : m.kind === "IMAGE" &&
                m.imageUrl &&
                /^\/api\/im\/images\/\d+$/.test(m.imageUrl) ? (
                <Image src={m.imageUrl} alt="聊天图片" className="imImage" />
              ) : m.share ? (
                <Button
                  className="imShare"
                  icon={<FileTextOutlined />}
                  onClick={() =>
                    m.kind === "DOCUMENT"
                      ? setPreviewDoc(m.share!.id)
                      : navigate(`/community?tab=latest&post=${m.share!.id}`)
                  }
                >
                  <span>
                    <Text type="secondary">{m.kind === "DOCUMENT" ? "公开文档" : "社区笔记"}</Text>
                    <br />
                    {m.share.title}
                  </span>
                </Button>
              ) : (
                <Text type="secondary">该分享已不可访问</Text>
              )}
              {m.quote && (
                <div className="imMessageQuote">
                  {m.quote.unavailable ? (
                    "原消息已不可用"
                  ) : (
                    <>
                      <strong>{m.quote.senderName}：</strong>
                      {m.quote.text}
                    </>
                  )}
                </div>
              )}
            </div>
          </Dropdown>
          {!selection && (
            <Dropdown menu={actionMenu(m)} trigger={["click"]}>
              <Button
                type="text"
                size="small"
                icon={<MoreOutlined />}
                aria-label={`消息操作 ${m.seq}`}
                className="imMessageMore"
              />
            </Dropdown>
          )}
        </div>
        {mine && m.kind !== "CALL" && (
          <span className="imMessageStatus">
            {active && active.type !== "GROUP" && active.peerReadSeq >= m.seq ? "已读" : "已发送"}
          </span>
        )}
      </div>
    );
  }

  /** 群聊与私聊使用同一个会话行组件，保留置顶、未读、新消息时间等共同信息。 */
  function conversationRow(c: Conversation) {
    const group = c.type === "GROUP";
    return (
      <button
        key={c.id}
        className={`imConversation${activeId === c.id ? " imConversationSelected" : ""}`}
        onClick={() => select(c)}
      >
        {group ? <GroupAvatar group={c.group} /> : avatar(c.member)}
        <span className="imConversationText">
          <span className="imConversationName">
            {group ? c.group.name : c.member.name} {c.pinned && <PushpinOutlined />}{" "}
            {c.muted && <SoundOutlined />}
          </span>
          <span className="imConversationExcerpt">
            {!!c.mentionCount && <span className="imMentionReminder">[有人@我] </span>}
            {group && c.lastMessage?.sender ? c.lastMessage.sender.name + "：" : ""}
            {previewText(c.lastMessage)}
          </span>
        </span>
        <span className="imConversationRight">
          <Text type="secondary">{chatTime(c.updatedAt)}</Text>
          <Badge count={c.unread} overflowCount={99} />
        </span>
      </button>
    );
  }

  const displayed = historySearch ? searchResults : list;
  const selected = selection ? [...selection.values()].sort((a, b) => a.seq - b.seq) : [];
  const activePending = pending.filter(
    (p) => p.conversation === activeId && !list.some((m) => m.client_key === p.key),
  );

  return (
    <div className="imPage">
      <div className="pageHead">
        <div>
          <div className="eyebrow">RESEARCH MESSAGES</div>
          <Title level={2}>消息中心</Title>
          <Text type="secondary">与实验室成员交流科研进展、实验问题与公开研究资料。</Text>
        </div>
        <Space wrap>
          <Tag color={connected ? "green" : "default"}>{connected ? "实时在线" : "正在同步"}</Tag>
          <Button icon={<ReloadOutlined />} onClick={imChanged}>
            刷新
          </Button>
          <Button icon={<TeamOutlined />} onClick={() => setCreateGroupOpen(true)}>
            创建群聊
          </Button>
          <Button
            type="primary"
            icon={<UserAddOutlined />}
            onClick={() => {
              setMemberSearch([]);
              setSearchOpen(true);
            }}
          >
            添加好友
          </Button>
        </Space>
      </div>
      {error && <Alert type="error" showIcon message={error} style={{ marginBottom: 12 }} />}
      <div className={active ? "imLayout imHasChat" : "imLayout"}>
        <Card className="imSidebar">
          <Tabs
            activeKey={tab}
            onChange={setTab}
            items={[
              {
                key: "recent",
                label: "最近会话",
                children: overview.conversations.length ? (
                  <div className="imConversationList">
                    {overview.conversations.map(conversationRow)}
                  </div>
                ) : (
                  <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无会话" />
                ),
              },
              {
                key: "friends",
                label: `好友 (${friends.length})`,
                children: friends.length ? (
                  friends.map((r) => friendRow(r, true))
                ) : (
                  <Empty
                    image={Empty.PRESENTED_IMAGE_SIMPLE}
                    description="添加实验室成员，开始聊天"
                  />
                ),
              },
              {
                key: "groups",
                label: `群聊 (${groups.length})`,
                children: groups.length ? (
                  <div className="imConversationList">{groups.map(conversationRow)}</div>
                ) : (
                  <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无群聊">
                    <Button onClick={() => setCreateGroupOpen(true)}>创建群聊</Button>
                  </Empty>
                ),
              },
              {
                key: "requests",
                label: (
                  <Badge count={incoming.length} offset={[8, -3]}>
                    好友申请
                  </Badge>
                ),
                children: requests.length ? (
                  requests.map((r) => friendRow(r))
                ) : (
                  <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无好友申请" />
                ),
              },
            ]}
          />
        </Card>
        <Card
          className="imChat"
          styles={{
            body: { display: "flex", flexDirection: "column", padding: 0, height: "100%" },
          }}
        >
          {!active ? (
            <div className="imChatEmpty">
              <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="选择好友或群聊开始聊天" />
              <Space>
                <Button onClick={() => setTab("friends")}>查看好友</Button>
                <Button onClick={() => setTab("groups")}>查看群聊</Button>
              </Space>
            </div>
          ) : (
            <>
              <div className="imChatHead">
                <Space>
                  <Button className="imMobileBack" type="text" onClick={() => setParams({})}>
                    返回
                  </Button>
                  {active.type === "GROUP" ? (
                    <GroupAvatar group={active.group} size={42} />
                  ) : (
                    avatar(active.member, 42)
                  )}
                  <div>
                    <Text strong>
                      {active.type === "GROUP" ? active.group.name : active.member.name}
                    </Text>
                    <br />
                    <Text type="secondary">
                      {active.type === "GROUP"
                        ? active.group.memberCount + " 位群成员"
                        : active.member.online
                          ? "在线"
                          : "离线"}
                    </Text>
                  </div>
                </Space>
                <Space wrap>
                  <Button
                    size="small"
                    icon={<PhoneOutlined />}
                    disabled={!active.canSend || voice.busy}
                    onClick={() => {
                      if (conversationCall && voice.currentId === conversationCall.id) voice.show();
                      else if (conversationCall) voice.start(active.id);
                      else if (active.type === "GROUP")
                        setCallPicker({ id: active.id, mode: "AUDIO" });
                      else voice.start(active.id);
                    }}
                  >
                    {conversationCall
                      ? voice.currentId === conversationCall.id
                        ? "返回通话"
                        : active.type === "GROUP"
                          ? "加入群通话"
                          : "接听通话"
                      : active.type === "GROUP"
                        ? "群语音通话"
                        : "语音通话"}
                  </Button>
                  {/* 视频通话沿用同一会话与群成员选择流程，进行中的通话通过原按钮返回。 */}
                  {!conversationCall && (
                    <Button
                      size="small"
                      icon={<VideoCameraOutlined />}
                      disabled={!active.canSend || voice.busy}
                      onClick={() => {
                        if (active.type === "GROUP")
                          setCallPicker({ id: active.id, mode: "VIDEO" });
                        else voice.start(active.id, undefined, "VIDEO");
                      }}
                    >
                      {active.type === "GROUP" ? "群视频通话" : "视频通话"}
                    </Button>
                  )}
                  {active.type === "GROUP" && (
                    <Button
                      size="small"
                      icon={<SettingOutlined />}
                      onClick={() => setSettingsGroup(active.id)}
                    >
                      群聊设置
                    </Button>
                  )}
                  <Button
                    size="small"
                    icon={<PushpinOutlined />}
                    onClick={() => preferences(active, { pinned: !active.pinned })}
                  >
                    {active.pinned ? "取消置顶" : "置顶"}
                  </Button>
                  <Button
                    size="small"
                    onClick={() => preferences(active, { muted: !active.muted })}
                  >
                    {active.muted ? "取消免打扰" : "免打扰"}
                  </Button>
                </Space>
              </div>
              <div className="imSearchLine">
                <Input.Search
                  key={active.id}
                  aria-label="搜索聊天记录"
                  placeholder="搜索聊天记录"
                  allowClear
                  size="small"
                  enterButton={<SearchOutlined />}
                  onSearch={(q) => void findHistory(q)}
                  value={searchInput}
                  onChange={(e) => {
                    setSearchInput(e.target.value);
                    if (!e.target.value && historySearch) void findHistory("");
                  }}
                />
                {historySearch && (
                  <Button type="link" size="small" onClick={() => void findHistory("")}>
                    返回聊天
                  </Button>
                )}
              </div>
              {!active.canSend && (
                <Alert
                  type="info"
                  banner
                  message="当前好友关系已结束或对方账号不可用，可继续查看历史消息。"
                />
              )}
              <div className="imHistory" ref={history}>
                {historySearch
                  ? searchOlder && (
                      <Button type="link" block onClick={() => findHistory(historySearch, true)}>
                        查看更多搜索结果
                      </Button>
                    )
                  : hasOlder && (
                      <Button block type="link" loading={olderBusy} onClick={loadOlder}>
                        加载更早消息
                      </Button>
                    )}
                {loading ? (
                  <Text type="secondary">正在加载消息...</Text>
                ) : (
                  !displayed.length && (
                    <Empty
                      image={Empty.PRESENTED_IMAGE_SIMPLE}
                      description={historySearch ? "没有匹配消息" : "开始交流吧"}
                    />
                  )
                )}
                {displayed.map(bubble)}
                {!historySearch &&
                  activePending.map((p) => (
                    <div className="imMessageRow imMessageMine" key={p.key}>
                      <div className="imBubble">
                        <span className="imText">
                          {p.kind === "TEXT" ? p.body : p.kind === "IMAGE" ? "[图片]" : "[分享]"}
                        </span>
                      </div>
                      <div className="imMessageStatus">
                        {p.state === "sending" ? (
                          "发送中"
                        ) : (
                          <Space>
                            <Text type="danger">发送失败</Text>
                            <Button
                              size="small"
                              type="link"
                              disabled={!active.canSend}
                              onClick={() => transmit(p)}
                            >
                              重试
                            </Button>
                            <Button
                              size="small"
                              type="link"
                              onClick={() =>
                                setPending((old) => old.filter((i) => i.key !== p.key))
                              }
                            >
                              移除
                            </Button>
                          </Space>
                        )}
                      </div>
                    </div>
                  ))}
              </div>
              {selection ? (
                <div className="imSelectionBar">
                  <Text strong>已选 {selected.length} 条</Text>
                  <Space wrap>
                    <Button
                      icon={<CopyOutlined />}
                      disabled={!selected.length}
                      onClick={() => void copyMessages(selected)}
                    >
                      复制
                    </Button>
                    <Button
                      icon={<ExportOutlined />}
                      disabled={!selected.length || selected.some((m) => m.kind === "CALL")}
                      onClick={() => startForward(selected)}
                    >
                      逐条转发
                    </Button>
                    <Button
                      icon={<FileTextOutlined />}
                      disabled={selected.length < 2 || selected.some((m) => m.kind === "CALL")}
                      onClick={() => startForward(selected, true)}
                    >
                      合并转发
                    </Button>
                    <Button
                      danger
                      icon={<DeleteOutlined />}
                      disabled={!selected.length}
                      onClick={() => deleteMessages(selected)}
                    >
                      删除
                    </Button>
                    <Button onClick={() => setSelection(undefined)}>取消多选</Button>
                  </Space>
                </div>
              ) : (
                <div className="imComposer">
                  <Space wrap className="imComposerTools">
                    <input
                      type="file"
                      accept="image/png,image/jpeg"
                      hidden
                      ref={fileInput}
                      onChange={(e) => {
                        const file = e.target.files?.[0];
                        e.target.value = "";
                        if (!file) return;
                        if (file.size > 10 * 1024 * 1024) {
                          message.error("图片最多10MB");
                          return;
                        }
                        send("IMAGE", "", file);
                      }}
                    />
                    <Button
                      type="text"
                      icon={<PictureOutlined />}
                      disabled={!active.canSend}
                      onClick={() => fileInput.current?.click()}
                    >
                      图片
                    </Button>
                    <Button
                      type="text"
                      icon={<FileTextOutlined />}
                      disabled={!active.canSend}
                      onClick={() => openShare("DOCUMENT")}
                    >
                      分享公开文档
                    </Button>
                    <Button
                      type="text"
                      icon={<MessageOutlined />}
                      disabled={!active.canSend}
                      onClick={() => openShare("POST")}
                    >
                      分享笔记
                    </Button>
                  </Space>
                  {quoteTo && (
                    <div className="imQuoteDraft">
                      <div>
                        <Text strong>引用 {senderName(quoteTo)}</Text>
                        <Text type="secondary">{previewText(quoteTo)}</Text>
                      </div>
                      <Button
                        type="text"
                        icon={<CloseOutlined />}
                        aria-label="取消引用"
                        onClick={() => setQuoteTo(undefined)}
                      />
                    </div>
                  )}
                  <MentionInput
                    key={active.id}
                    groupId={active.type === "GROUP" ? active.id : undefined}
                    userId={user.id}
                    inputRef={messageInput}
                    value={draft}
                    mentions={draftMentions}
                    disabled={!active.canSend}
                    onChange={(text, mentions) => {
                      setDraft(text);
                      setDraftMentions(mentions);
                    }}
                    onSend={sendText}
                  />
                  <div className="imSend">
                    <Button
                      type="primary"
                      icon={<SendOutlined />}
                      disabled={!active.canSend || !draft.trim()}
                      onClick={sendText}
                    >
                      发送
                    </Button>
                  </div>
                </div>
              )}
            </>
          )}
        </Card>
      </div>
      <Modal
        title="搜索实验室成员"
        open={searchOpen}
        onCancel={() => setSearchOpen(false)}
        footer={null}
      >
        <Input.Search
          placeholder="搜索成员昵称或编号"
          aria-label="搜索成员"
          enterButton="搜索"
          loading={searchingMembers}
          onSearch={findMembers}
        />
        <div className="imMemberResults">
          {memberSearch.length ? (
            memberSearch.map((r) => friendRow(r))
          ) : (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="输入昵称查询成员" />
          )}
        </div>
      </Modal>
      <Modal
        title={shareKind === "DOCUMENT" ? "分享公开文档" : "分享公开社区笔记"}
        open={!!shareKind}
        onCancel={() => setShareKind(undefined)}
        footer={null}
      >
        <Input.Search
          placeholder="搜索标题"
          onSearch={(q) => shareKind && findShare(shareKind, q)}
          loading={shareBusy}
        />
        <div className="imMemberResults">
          {shareItems.length ? (
            shareItems.map((source) => (
              <Button
                block
                className="imSourceChoice"
                key={source.id}
                onClick={() => {
                  if (shareKind) send(shareKind, String(source.id));
                  setShareKind(undefined);
                }}
              >
                {source.title}
              </Button>
            ))
          ) : (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="暂无可分享的公开资料" />
          )}
        </div>
      </Modal>
      {forwarding && (
        <ForwardDialog
          sourceId={forwarding.sourceId}
          merge={forwarding.merge}
          messages={forwarding.messages}
          conversations={overview.conversations}
          onClose={() => setForwarding(undefined)}
          onForwarded={(id, items) => {
            setForwarding(undefined);
            setSelection(undefined);
            if (currentId.current === id) {
              setList((old) => visibleMessages(mergeMessages(old, items)));
              scrollBottom();
            }
          }}
        />
      )}
      {createGroupOpen && (
        <CreateGroupDialog
          friends={friends}
          onClose={() => setCreateGroupOpen(false)}
          onCreated={(id) => {
            setCreateGroupOpen(false);
            setTab("recent");
            setParams({ group: String(id) });
          }}
        />
      )}
      {settingsGroup !== undefined && active?.type === "GROUP" && active.id === settingsGroup && (
        <GroupSettings
          key={settingsGroup}
          id={settingsGroup}
          userId={user.id}
          friends={friends}
          onClose={() => setSettingsGroup(undefined)}
          onMemberClick={setMemberProfile}
          onLeave={() => {
            setSettingsGroup(undefined);
            setParams({});
          }}
        />
      )}
      {callPicker !== undefined && (
        <GroupCallPicker
          key={callPicker.id}
          groupId={callPicker.id}
          callMode={callPicker.mode}
          userId={user.id}
          onClose={() => setCallPicker(undefined)}
          onStart={(ids) => {
            const group = callPicker;
            setCallPicker(undefined);
            voice.start(group.id, ids, group.mode);
          }}
        />
      )}
      {memberProfile && (
        <MemberProfile
          member={memberProfile}
          key={memberProfile.id}
          onClose={() => setMemberProfile(undefined)}
          onChat={() => {
            setMemberProfile(undefined);
            setSettingsGroup(undefined);
          }}
        />
      )}
      {meetingDetailId !== undefined && (
        <MeetingMinutesDialog
          key={meetingDetailId}
          callId={meetingDetailId}
          onClose={() => setMeetingDetailId(undefined)}
        />
      )}
      {mergedDetailId !== undefined && (
        <MergedRecordDetail
          key={mergedDetailId}
          messageId={mergedDetailId}
          onClose={() => setMergedDetailId(undefined)}
          onShare={(kind, id) => {
            setMergedDetailId(undefined);
            if (kind === "DOCUMENT") setPreviewDoc(id);
            else navigate(`/community?tab=latest&post=${id}`);
          }}
        />
      )}
      {previewDoc !== undefined && (
        <Preview id={previewDoc} onClose={() => setPreviewDoc(undefined)} />
      )}
    </div>
  );
}
