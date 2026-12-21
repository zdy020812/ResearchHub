import { useEffect, useRef, useState } from "react";
import { useNavigate, useSearchParams } from "react-router-dom";
import {
  Alert,
  Avatar,
  Badge,
  Button,
  Card,
  Empty,
  Image,
  Input,
  Modal,
  Space,
  Tabs,
  Tag,
  Typography,
  message,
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
} from "@ant-design/icons";
import { api, type User } from "../api";
import Preview from "../library/Preview";
import FriendActions from "./FriendActions";
import { useVoiceCalls } from "./VoiceCalls";
import GroupCallPicker from "./GroupCallPicker";
import MemberProfile, { MemberAvatarButton } from "./MemberProfile";
import { CreateGroupDialog, GroupAvatar, GroupSettings } from "./GroupDialogs";
import {
  chatTime,
  callRecordText,
  type CallMode,
  imChanged,
  IM_CHANGED,
  previewText,
  type ChatMessage,
  type Conversation,
  type Kind,
  type Member,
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
  const [pending, setPending] = useState<Pending[]>([]);
  const [searchInput, setSearchInput] = useState("");
  const [historySearch, setHistorySearch] = useState<string>();
  const [searchResults, setSearchResults] = useState<ChatMessage[]>([]);
  const [searchOlder, setSearchOlder] = useState(false);
  const [shareKind, setShareKind] = useState<"DOCUMENT" | "POST">();
  const [shareItems, setShareItems] = useState<Source[]>([]);
  const [shareBusy, setShareBusy] = useState(false);
  const [previewDoc, setPreviewDoc] = useState<number>();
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
        if (!initialized) {
          const latest = await api<ChatMessage[]>(
            `/im/conversations/${activeId}/messages?size=${pageSize}`,
          );
          if (!alive) return;
          setList((old) => mergeMessages(old, latest));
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
              setList((old) => mergeMessages(old, batch));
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
      setList((current) => mergeMessages(current, old));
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
        result = await api<ChatMessage>(`/im/conversations/${item.conversation}/images`, {
          method: "POST",
          body: form,
        });
      } else {
        result = await api<ChatMessage>(`/im/conversations/${item.conversation}/messages`, {
          method: "POST",
          body: JSON.stringify({ clientKey: item.key, kind: item.kind, body: item.body }),
        });
      }
      setPending((old) => old.filter((p) => p.key !== item.key));
      if (currentId.current === item.conversation) {
        setList((old) => mergeMessages(old, [result]));
        scrollBottom();
      }
      imChanged();
    } catch (e) {
      setPending((old) => old.map((p) => (p.key === item.key ? { ...p, state: "failed" } : p)));
      message.error((e as Error).message);
    }
  }

  function send(kind: Kind, body: string, file?: File) {
    if (!active?.canSend || (!body.trim() && kind !== "IMAGE")) return;
    void transmit({
      key: crypto.randomUUID(),
      conversation: active.id,
      kind,
      body,
      file,
      state: "sending",
    });
  }

  function sendText() {
    if (!draft.trim() || !active?.canSend) return;
    send("TEXT", draft.trim());
    setDraft("");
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
      setSearchResults((old) => (more ? mergeMessages(old, rows) : rows));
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

  /** 根据消息类型展示文本、受控图片或公开资料卡片，已读状态使用对方的阅读游标。 */
  function bubble(m: ChatMessage) {
    const mine = m.sender_id === user.id;
    return (
      <div className={`imMessageRow${mine ? " imMessageMine" : ""}`} key={m.seq}>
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
        <div className="imBubble">
          {m.kind === "TEXT" ? (
            <span className="imText">{m.text}</span>
          ) : m.kind === "CALL" ? (
            <span
              className={`imCallRecord${m.call?.missed || m.call?.declined ? " imCallRecordMissed" : ""}`}
            >
              {m.call?.mode === "VIDEO" ? <VideoCameraOutlined /> : <PhoneOutlined />}{" "}
              {m.call ? callRecordText(m.call) : "通话记录"}
            </span>
          ) : m.kind === "IMAGE" && m.imageUrl && /^\/api\/im\/images\/\d+$/.test(m.imageUrl) ? (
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
                <Input.TextArea
                  aria-label="消息正文"
                  autoSize={{ minRows: 3, maxRows: 6 }}
                  value={draft}
                  maxLength={4000}
                  disabled={!active.canSend}
                  placeholder="输入消息，Enter 发送，Shift + Enter 换行"
                  onChange={(e) => setDraft(e.target.value)}
                  onPressEnter={(e) => {
                    if (!e.shiftKey && !e.nativeEvent.isComposing) {
                      e.preventDefault();
                      sendText();
                    }
                  }}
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
      {previewDoc !== undefined && (
        <Preview id={previewDoc} onClose={() => setPreviewDoc(undefined)} />
      )}
    </div>
  );
}
