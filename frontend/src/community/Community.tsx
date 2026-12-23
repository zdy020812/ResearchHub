/**
 * 经验社区主页面：列表筛选、笔记详情、评论互动、成员关注以及笔记编辑。状态按列表、详情、编辑器与弹窗分别维护。
 * 图片插入先记住正文选择范围，编辑确认上传后再插入该位置；公开发布另有内容共享确认。
 */
import { useEffect, useRef, useState } from "react";
import {
  Avatar,
  Alert,
  Button,
  Card,
  Checkbox,
  Drawer,
  Empty,
  Form,
  Input,
  Image,
  Modal,
  Radio,
  Select,
  Space,
  Spin,
  Tabs,
  Tag,
  Typography,
  Upload,
  message,
} from "antd";
import {
  CommentOutlined,
  EditOutlined,
  EyeOutlined,
  HeartFilled,
  HeartOutlined,
  PictureOutlined,
  PlusOutlined,
  ReloadOutlined,
  StarFilled,
  StarOutlined,
  UserAddOutlined,
} from "@ant-design/icons";
import { useSearchParams } from "react-router-dom";
import { api, type User } from "../api";
import type { TextAreaRef } from "antd/es/input/TextArea";
import CommunityImageEditor from "./CommunityImageEditor";
import CommentComposer from "./CommentComposer";
import MarkdownContent from "./MarkdownContent";
import CommunityPostPreview from "./CommunityPostPreview";
import FriendActions from "../im/FriendActions";
import { AttendanceMiniCard } from "../attendance/Attendance";
import { beijing, type Comment, type Member, type Post, type PostPage } from "./types";
const { Title, Text, Paragraph } = Typography;
const blank = {
  title: "",
  body: "",
  tags: [] as string[],
  visibility: "PRIVATE" as "PRIVATE" | "PUBLIC",
  publicConsent: false,
};
type Confirm = {
  title: string;
  description: string;
  run: () => Promise<unknown>;
  success?: string;
};
/**
 * 渲染Community组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function Community({ user }: { user: User }) {
  const [params, setParams] = useSearchParams();
  const mode = params.get("tab") || "latest";
  const postId = params.get("post");
  const activePostId = useRef(postId);
  activePostId.current = postId;
  const [items, setItems] = useState<Post[]>([]),
    [next, setNext] = useState(""),
    [loading, setLoading] = useState(true),
    [loadingMore, setLoadingMore] = useState(false),
    [error, setError] = useState(""),
    [tick, setTick] = useState(0);
  const [search, setSearch] = useState(""),
    [query, setQuery] = useState(""),
    [tag, setTag] = useState(""),
    [author, setAuthor] = useState<Member>();
  const [post, setPost] = useState<Post>(),
    [detailError, setDetailError] = useState(""),
    [detailLoading, setDetailLoading] = useState(false);
  const [comments, setComments] = useState<Comment[]>([]),
    [commentNext, setCommentNext] = useState(""),
    [replyTo, setReplyTo] = useState<Comment>(),
    [commentBusy, setCommentBusy] = useState(false),
    [commentPreviewOpen, setCommentPreviewOpen] = useState(false);
  const [member, setMember] = useState<Member>(),
    [common, setCommon] = useState<Member[]>([]),
    [members, setMembers] = useState<Member[] | null>(null);
  const [editor, setEditor] = useState<{ id?: number; revision?: number } | null>(null),
    [draft, setDraft] = useState(blank),
    [dirty, setDirty] = useState(false),
    [saving, setSaving] = useState(false),
    [publishConfirm, setPublishConfirm] = useState(false),
    [editorTab, setEditorTab] = useState("write");
  const [confirm, setConfirm] = useState<Confirm>(),
    [confirmBusy, setConfirmBusy] = useState(false),
    [pending, setPending] = useState<Set<string>>(new Set());
  const createKey = useRef(crypto.randomUUID()),
    requestNumber = useRef(0);
  const [imageFile, setImageFile] = useState<File | null>(null);
  const bodyInput = useRef<TextAreaRef>(null),
    editorGeneration = useRef(0),
    caret = useRef({ start: 0, end: 0 }),
    imageTarget = useRef<{ session: number; start: number; end: number }>(),
    restoreRange = useRef<{ start: number; end: number } | null>(null);
  /**
   * 保存正文当前的选择起止位置，弹窗打开后仍可回到原插入点。
   */
  function captureCaret() {
    const input = bodyInput.current?.resizableTextArea?.textArea;
    if (input) caret.current = { start: input.selectionStart, end: input.selectionEnd };
  }
  /**
   * 记录图片对应的编辑会话和光标范围，打开本地图片编辑器。
   */
  function selectImage(file: File) {
    captureCaret();
    imageTarget.current = { session: editorGeneration.current, ...caret.current };
    setImageFile(file);
    return false;
  }
  /**
   * 上传成功后在原选择范围插入 Markdown，并保存需要恢复的光标位置。
   */
  function insertImage(url: string) {
    const target = imageTarget.current;
    if (!target || target.session !== editorGeneration.current) return;
    setDraft((previous) => {
      const start = Math.min(target.start, previous.body.length),
        end = Math.min(Math.max(start, target.end), previous.body.length);
      const snippet = `${start ? "\n\n" : ""}![图片](${url})\n\n`;
      restoreRange.current = { start: start + snippet.length, end: start + snippet.length };
      return {
        ...previous,
        body: previous.body.slice(0, start) + snippet + previous.body.slice(end),
      };
    });
    setDirty(true);
    message.success("图片已处理并插入正文");
  }
  /**
   * 关闭图片弹窗后恢复正文焦点和选择位置。
   */
  function imageClosed() {
    const range = restoreRange.current;
    restoreRange.current = null;
    if (!range) return;
    const input = bodyInput.current?.resizableTextArea?.textArea;
    if (input) {
      input.focus({ preventScroll: true });
      input.setSelectionRange(range.start, range.end);
      caret.current = range;
    }
  }
  const refresh = () => setTick((n) => n + 1);
  const listPath = (cursor = "") =>
    "/posts?" +
    new URLSearchParams({
      mode,
      cursor,
      search: query,
      tag,
      ...(author ? { author: String(author.id) } : {}),
    });
  useEffect(() => {
    let alive = true;
    setLoading(true);
    setError("");
    api<PostPage>(listPath())
      .then((p) => {
        if (alive) {
          setItems(p.items);
          setNext(p.nextCursor);
        }
      })
      .catch((e) => {
        if (alive) setError(e.message);
      })
      .finally(() => {
        if (alive) setLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [mode, query, tag, author?.id, tick]);
  useEffect(() => {
    void api("/community/visit", { method: "POST" }).catch(() => {});
  }, []);
  useEffect(() => {
    let alive = true;
    setPost(undefined);
    setDetailError("");
    if (!postId) return;
    setDetailLoading(true);
    api<Post>(`/posts/${postId}`)
      .then((p) => {
        if (alive) setPost(p);
      })
      .catch((e) => {
        if (alive) setDetailError(e.message);
      })
      .finally(() => {
        if (alive) setDetailLoading(false);
      });
    return () => {
      alive = false;
    };
  }, [postId, tick]);
  useEffect(() => {
    setComments([]);
    setCommentNext("");
    setReplyTo(undefined);
    setCommentBusy(false);
    setCommentPreviewOpen(false);
    if (post && post.visibility === "PUBLIC" && !post.hidden) void loadComments(post.id);
  }, [post?.id, post?.visibility, post?.hidden]);
  /**
   * 按笔记与游标加载评论，追加时去重以避免重复展示。
   */
  async function loadComments(id: number, after = "", append = false) {
    try {
      const p = await api<{ items: Comment[]; nextCursor: string }>(
        `/posts/${id}/comments?after=${after || 0}`,
      );
      // 用户可能在网络请求结束前切换笔记，不把旧评论写入新详情。
      if (activePostId.current !== String(id)) return;
      setComments((old) =>
        append ? [...old, ...p.items.filter((c) => !old.some((x) => x.id === c.id))] : p.items,
      );
      setCommentNext(p.nextCursor);
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  /**
   * 通过URL参数打开详情，使刷新后仍能定位当前笔记。
   */
  function openPost(id: number) {
    setParams({ tab: mode, post: String(id) });
  }
  /**
   * 移除详情选择并关闭阅读面板。
   */
  function closePost() {
    setParams({ tab: mode });
    setPost(undefined);
  }
  /**
   * 同步列表与当前详情中的同一笔记，避免计数显示不一致。
   */
  function patch(p: Post) {
    setItems((old) => old.map((v) => (v.id === p.id ? p : v)));
    setPost((old) => (old?.id === p.id ? p : old));
  }
  /**
   * 按当前游标加载下一页并合并已加载记录。
   */
  async function more() {
    setLoadingMore(true);
    try {
      const p = await api<PostPage>(listPath(next));
      setItems((old) => [...old, ...p.items.filter((v) => !old.some((x) => x.id === v.id))]);
      setNext(p.nextCursor);
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setLoadingMore(false);
    }
  }
  /**
   * 先乐观更新点赞/收藏，服务端失败后恢复原状态。
   */
  async function react(p: Post, kind: "like" | "favorite") {
    const key = `${p.id}:${kind}`;
    if ([...pending].some((k) => k.startsWith(`${p.id}:`))) return;
    const enabled = kind === "like" ? !p.liked : !p.favorited;
    setPending((old) => new Set(old).add(key));
    patch({
      ...p,
      ...(kind === "like"
        ? { liked: enabled, likes: p.likes + (enabled ? 1 : -1) }
        : { favorited: enabled, favorites: p.favorites + (enabled ? 1 : -1) }),
    });
    try {
      patch(await api<Post>(`/posts/${p.id}/${kind}`, { method: enabled ? "PUT" : "DELETE" }));
    } catch (e) {
      patch(p);
      message.error((e as Error).message);
    } finally {
      setPending((old) => {
        const next = new Set(old);
        next.delete(key);
        return next;
      });
    }
  }
  /**
   * 设置关注目标状态，刷新受影响的动态与成员信息。
   */
  async function follow(target: Member, enabled: boolean) {
    const key = `follow:${target.id}`;
    if (pending.has(key)) return;
    setPending((old) => new Set(old).add(key));
    const update = (value: boolean) => {
      setItems((old) =>
        old.map((p) => (p.author.id === target.id ? { ...p, following: value } : p)),
      );
      setPost((old) => (old?.author.id === target.id ? { ...old, following: value } : old));
      setMember((old) => (old?.id === target.id ? { ...old, following: value } : old));
    };
    update(enabled);
    try {
      const result = await api<Member>(`/users/${target.id}/follow`, {
        method: enabled ? "PUT" : "DELETE",
      });
      setMember((old) => (old?.id === target.id ? result : old));
      if (mode === "following") refresh();
    } catch (e) {
      update(!enabled);
      message.error((e as Error).message);
    } finally {
      setPending((old) => {
        const next = new Set(old);
        next.delete(key);
        return next;
      });
    }
  }
  /**
   * 异步读取成员资料与共同关注，忽略较早点击产生的迟到结果。
   */
  async function profile(target: Member) {
    const request = ++requestNumber.current;
    setMember(target);
    setCommon([]);
    try {
      const [person, mutual] = await Promise.all([
        api<Member>(`/community/members/${target.id}`),
        api<Member[]>(`/users/${target.id}/common-follows`),
      ]);
      if (requestNumber.current === request) {
        setMember(person);
        setCommon(mutual);
      }
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  /**
   * 读取当前笔记的点赞成员。
   */
  async function likers(p: Post) {
    try {
      setMembers(await api<Member[]>(`/posts/${p.id}/likes`));
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  /**
   * 重置新建笔记草稿、会话标识和创建请求键。
   */
  function newPost() {
    editorGeneration.current++;
    caret.current = { start: 0, end: 0 };
    createKey.current = crypto.randomUUID();
    setDraft({ ...blank, tags: [] });
    setEditor({});
    setDirty(false);
    setEditorTab("write");
  }
  /**
   * 读取完整正文后建立编辑草稿，保存时携带当时修订版本。
   */
  async function editPost(p: Post) {
    try {
      const full = p.body == null ? await api<Post>(`/posts/${p.id}`) : p;
      editorGeneration.current++;
      caret.current = { start: (full.body || "").length, end: (full.body || "").length };
      setDraft({
        title: full.title,
        body: full.body || "",
        tags: full.tags,
        visibility: full.visibility,
        publicConsent: full.visibility === "PUBLIC",
      });
      setEditor({ id: p.id, revision: full.revision });
      setDirty(false);
      setEditorTab("write");
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  /**
   * 更新当前草稿并标记存在未保存修改。
   */
  function change(values: Partial<typeof blank>) {
    setDraft((old) => ({ ...old, ...values }));
    setDirty(true);
  }
  /**
   * 检查未保存内容及进行中的操作，决定是否确认放弃。
   */
  function closeEditor() {
    if (saving || imageFile) return;
    if (dirty)
      setConfirm({
        title: "放弃未保存的修改？",
        description: "这次修改还没有保存到服务器。",
        run: async () => {
          setEditor(null);
          setDirty(false);
        },
      });
    else setEditor(null);
  }
  /**
   * 提交当前草稿；成功后刷新数据，失败保留输入供继续修改。
   */
  async function save() {
    if (!draft.title.trim() || !draft.body.trim()) {
      message.warning("请填写标题和正文");
      return;
    }
    if (draft.visibility === "PUBLIC" && !draft.publicConsent) {
      message.warning("公开前请勾选内容共享确认");
      return;
    }
    setSaving(true);
    try {
      const p = await api<Post>(editor?.id ? `/posts/${editor.id}` : "/posts", {
        method: editor?.id ? "PUT" : "POST",
        headers: editor?.id ? {} : { "Idempotency-Key": createKey.current },
        body: JSON.stringify({ ...draft, revision: editor?.revision }),
      });
      setEditor(null);
      setDirty(false);
      setPublishConfirm(false);
      setParams({ tab: "mine", post: String(p.id) });
      refresh();
      message.success(p.visibility === "PUBLIC" ? "笔记已公开发布" : "私密草稿已保存");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setSaving(false);
    }
  }
  /** 评论提交后重新读取当前笔记及讨论，避免同时有其他成员评论时计数落后。 */
  async function commentPosted(id: number) {
    await loadComments(id);
    try {
      patch(await api<Post>(`/posts/${id}`));
    } catch (error) {
      if (activePostId.current === String(id)) message.error((error as Error).message);
    }
  }
  /**
   * 执行已确认的业务动作，完成后刷新页面数据。
   */
  async function runConfirm() {
    if (!confirm) return;
    setConfirmBusy(true);
    try {
      await confirm.run();
      if (confirm.success) message.success(confirm.success);
      setConfirm(undefined);
      refresh();
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setConfirmBusy(false);
    }
  }
  const face = (m: Member) => (
    <Avatar src={m.avatar || undefined} alt={`${m.name}的头像`}>
      {m.name[0]}
    </Avatar>
  );
  const authorLine = (p: Post) => (
    <div className="communityAuthor">
      <Button type="text" onClick={() => profile({ ...p.author, following: p.following })}>
        {face(p.author)}
        <span>{p.author.name}</span>
      </Button>
      <Text type="secondary">{beijing(p.publishedAt || p.createdAt)}</Text>
      {p.author.id !== user.id && (
        <Button
          size="small"
          type={p.following ? "default" : "link"}
          loading={pending.has(`follow:${p.author.id}`)}
          onClick={() => follow(p.author, !p.following)}
        >
          {p.following ? "已关注" : "关注"}
        </Button>
      )}
    </div>
  );
  const controls = (p: Post) => (
    <Space wrap size={4}>
      <Button
        aria-label={`点赞 ${p.likes}`}
        icon={p.liked ? <HeartFilled /> : <HeartOutlined />}
        type={p.liked ? "primary" : "text"}
        disabled={[...pending].some((k) => k.startsWith(`${p.id}:`))}
        onClick={() => react(p, "like")}
      >
        {p.likes}
      </Button>
      <Button
        aria-label={`收藏 ${p.favorites}`}
        icon={p.favorited ? <StarFilled /> : <StarOutlined />}
        type="text"
        disabled={[...pending].some((k) => k.startsWith(`${p.id}:`))}
        onClick={() => react(p, "favorite")}
      >
        {p.favorites}
      </Button>
      <Button icon={<CommentOutlined />} type="text" onClick={() => openPost(p.id)}>
        {p.comments}
      </Button>
      <Button type="link" onClick={() => likers(p)}>
        谁赞过
      </Button>
    </Space>
  );
  return (
    <>
      <div className="pageHead communityPageHead">
        <div>
          <div className="eyebrow">RESEARCH COMMUNITY</div>
          <Title level={2}>经验社区</Title>
          <Paragraph type="secondary">记录实验中的发现，让一次排障帮助下一位同伴。</Paragraph>
        </div>
        <Space>
          <Button aria-label="刷新" icon={<ReloadOutlined />} onClick={refresh}>
            刷新
          </Button>
          <Button aria-label="写笔记" type="primary" icon={<PlusOutlined />} onClick={newPost}>
            写笔记
          </Button>
        </Space>
      </div>
      <div className="communityLayout">
        <main className="communityMain">
          <Tabs
            activeKey={mode}
            onChange={(tab) => {
              setParams({ tab });
              setAuthor(undefined);
              setTag("");
              setQuery("");
              setSearch("");
            }}
            items={[
              { key: "latest", label: "最新笔记" },
              { key: "following", label: "关注动态" },
              { key: "hot", label: "近7天热榜" },
              { key: "favorites", label: "我的收藏" },
              { key: "mine", label: "我的笔记" },
            ]}
          />
          <div className="communityFilters">
            <Input.Search
              aria-label="搜索社区笔记"
              placeholder="搜索笔记标题或正文"
              value={search}
              onChange={(e) => setSearch(e.target.value)}
              onSearch={setQuery}
              allowClear
            />
            {tag && (
              <Tag closable onClose={() => setTag("")}>
                标签：{tag}
              </Tag>
            )}
            {author && (
              <Tag closable onClose={() => setAuthor(undefined)}>
                作者：{author.name}
              </Tag>
            )}
          </div>
          {mode === "hot" && (
            <Alert
              showIcon
              type="info"
              message="近7天公开笔记 Top 30"
              description="热度 = 点赞 × 2 + 收藏 × 3 + 有效评论数。撤回或下架的笔记不参与排名。"
            />
          )}
          {mode === "mine" && (
            <Alert
              type="info"
              showIcon
              message="私密草稿仅自己可见。公开发布后，其他已登录成员才可浏览和互动。"
            />
          )}
          {error ? (
            <Alert type="error" message={error} action={<Button onClick={refresh}>重试</Button>} />
          ) : loading ? (
            <div className="communityLoading">
              <Spin />
            </div>
          ) : items.length === 0 ? (
            <Card className="communityEmpty">
              <Empty
                description={
                  mode === "following"
                    ? "还没有关注动态，去最新笔记中关注感兴趣的作者"
                    : mode === "favorites"
                      ? "收藏有帮助的笔记，下次可以在这里找到"
                      : mode === "mine"
                        ? "记录第一篇科研笔记，也可以先保存为私密草稿"
                        : "暂时没有符合条件的笔记"
                }
              />
              <Button
                type="primary"
                onClick={mode === "following" ? () => setParams({ tab: "latest" }) : newPost}
              >
                {mode === "following" ? "浏览最新笔记" : "写一篇笔记"}
              </Button>
            </Card>
          ) : (
            <div className="communityPostList">
              {items.map((p, i) => (
                <Card key={p.id} className="communityPostCard">
                  <div className="communityPostTop">
                    {authorLine(p)}
                    {mode === "hot" && <span className="communityRank">{i + 1}</span>}
                  </div>
                  <Button type="link" className="communityPostTitle" onClick={() => openPost(p.id)}>
                    {p.title}
                  </Button>
                  <div>
                    <Space wrap>
                      {p.visibility === "PRIVATE" && <Tag>私密草稿</Tag>}
                      {p.hidden && <Tag color="red">已下架</Tag>}
                      {p.tags.map((t) => (
                        <Tag key={t} onClick={() => setTag(t)} className="communityTag">
                          {t}
                        </Tag>
                      ))}
                    </Space>
                  </div>
                  <CommunityPostPreview post={p} onOpen={() => openPost(p.id)} />
                  <div className="communityPostBottom">
                    {p.visibility === "PUBLIC" && !p.hidden ? (
                      controls(p)
                    ) : (
                      <Text type="secondary">
                        {p.hidden
                          ? `下架原因：${p.moderation_reason}`
                          : "保存的内容不会出现在其他成员的社区中"}
                      </Text>
                    )}
                    {p.mine && (
                      <Button type="link" icon={<EditOutlined />} onClick={() => editPost(p)}>
                        编辑
                      </Button>
                    )}
                  </div>
                </Card>
              ))}
            </div>
          )}
          {!loading && next && (
            <Button block loading={loadingMore} onClick={more} className="communityLoadMore">
              加载更多
            </Button>
          )}
        </main>
        <aside className="communityAside">
          <AttendanceMiniCard />
          <Card title="值得分享的经验">
            <Paragraph>
              一次环境配置、一张实验对比表、一个踩过的坑，都可以成为有用的笔记。
            </Paragraph>
            <Paragraph type="secondary">
              发布前检查正文和图片。公开笔记对所有已登录成员可见；可随时撤回为私密草稿。
            </Paragraph>
            <Button icon={<EditOutlined />} onClick={newPost}>
              记录一次发现
            </Button>
          </Card>
        </aside>
      </div>
      <Drawer
        width={960}
        title="笔记详情"
        open={!!postId}
        onClose={closePost}
        // 图片大图打开时，Esc 只用于关闭大图，避免同时退出评论所在的详情。
        keyboard={!commentPreviewOpen}
        destroyOnClose
      >
        {detailLoading ? (
          <Spin />
        ) : detailError ? (
          <Alert type="error" message={detailError} />
        ) : (
          post && (
            <>
              <div className="communityReaderHead">
                {authorLine(post)}
                <Title level={2}>{post.title}</Title>
                <Space wrap>
                  {post.tags.map((t) => (
                    <Tag key={t}>{t}</Tag>
                  ))}
                  {post.visibility === "PRIVATE" && <Tag>私密草稿</Tag>}
                  {post.hidden && <Tag color="red">已下架</Tag>}
                </Space>
                {post.hidden && (
                  <Alert type="warning" message={`下架原因：${post.moderation_reason}`} />
                )}
              </div>
              <MarkdownContent body={post.body || ""} />
              <div className="communityReaderActions">
                {post.visibility === "PUBLIC" && !post.hidden && controls(post)}
                {post.mine && (
                  <Space wrap>
                    <Button onClick={() => editPost(post)}>编辑笔记</Button>
                    {post.visibility === "PUBLIC" && (
                      <Button
                        onClick={() =>
                          setConfirm({
                            title: "撤回这篇公开笔记？",
                            description:
                              "正文和图片将仅自己可见，其他成员的动态、收藏和热榜也将停止展示。",
                            run: async () => {
                              await api(`/posts/${post.id}/withdraw`, {
                                method: "POST",
                                body: JSON.stringify({ revision: post.revision }),
                              });
                            },
                            success: "已撤回为私密草稿",
                          })
                        }
                      >
                        撤回公开
                      </Button>
                    )}
                    <Button
                      danger
                      onClick={() =>
                        setConfirm({
                          title: "删除这篇笔记？",
                          description: "删除后将无法在社区中访问。",
                          run: async () => {
                            await api(`/posts/${post.id}?revision=${post.revision}`, {
                              method: "DELETE",
                            });
                            closePost();
                          },
                          success: "笔记已删除",
                        })
                      }
                    >
                      删除笔记
                    </Button>
                  </Space>
                )}
              </div>
              {post.visibility === "PUBLIC" && !post.hidden && (
                <section className="communityComments">
                  <Title level={4}>讨论 · {post.comments}</Title>
                  <CommentComposer
                    key={post.id}
                    postId={post.id}
                    replyTo={replyTo}
                    onCancelReply={() => setReplyTo(undefined)}
                    onPosted={() => commentPosted(post.id)}
                    onBusyChange={setCommentBusy}
                    onPreviewChange={setCommentPreviewOpen}
                  />
                  {comments.map((c) => (
                    <div className="communityComment" key={c.id}>
                      <div className="communityAuthor">
                        <Button type="text" onClick={() => profile(c.author)}>
                          {face(c.author)}
                          {c.author.name}
                        </Button>
                        <Text type="secondary">{beijing(c.createdAt)}</Text>
                        <Button
                          type="link"
                          size="small"
                          disabled={commentBusy}
                          onClick={() => setReplyTo(c)}
                        >
                          回复
                        </Button>
                        {(c.mine || user.role === "ADMIN") && (
                          <Button
                            type="link"
                            danger
                            disabled={commentBusy}
                            onClick={() =>
                              setConfirm({
                                title: "删除这条评论？",
                                description: "删除后不再向成员展示。",
                                run: async () => {
                                  await api(`/comments/${c.id}`, { method: "DELETE" });
                                  if (replyTo?.id === c.id) setReplyTo(undefined);
                                  await commentPosted(post.id);
                                },
                              })
                            }
                          >
                            删除
                          </Button>
                        )}
                      </div>
                      <div className="communityCommentContent">
                        {c.replyTo && (
                          <Text type="secondary" className="communityCommentReply">
                            回复{" "}
                            {c.replyTo.name ? <strong>{c.replyTo.name}</strong> : "已不可用的评论"}
                          </Text>
                        )}
                        {c.body && <p>{c.body}</p>}
                        {!!c.images?.length && (
                          <Image.PreviewGroup preview={{ onVisibleChange: setCommentPreviewOpen }}>
                            <div className="communityCommentImages">
                              {c.images.map((url, index) => (
                                <Image key={url} src={url} alt={`评论图片 ${index + 1}`} />
                              ))}
                            </div>
                          </Image.PreviewGroup>
                        )}
                      </div>
                    </div>
                  ))}
                  {commentNext && (
                    <Button onClick={() => loadComments(post.id, commentNext, true)}>
                      更多评论
                    </Button>
                  )}
                </section>
              )}
            </>
          )
        )}
      </Drawer>
      <Modal
        open={editor !== null}
        title={editor?.id ? "编辑笔记" : "写一篇科研笔记"}
        width={1100}
        keyboard={!imageFile}
        closable={!imageFile}
        onCancel={closeEditor}
        maskClosable={false}
        footer={
          <Space>
            <Button disabled={saving || !!imageFile} onClick={closeEditor}>
              取消
            </Button>
            <Button
              type="primary"
              disabled={!!imageFile}
              loading={saving}
              onClick={() =>
                draft.visibility === "PUBLIC" ? setPublishConfirm(true) : void save()
              }
            >
              {draft.visibility === "PUBLIC" ? "发布笔记" : "保存私密草稿"}
            </Button>
          </Space>
        }
      >
        <Form layout="vertical" className="communityEditor">
          <Form.Item label="标题" required>
            <Input
              aria-label="笔记标题"
              placeholder="用一句话说明你的发现"
              maxLength={160}
              showCount
              value={draft.title}
              onChange={(e) => change({ title: e.target.value })}
            />
          </Form.Item>
          <Form.Item label="标签（最多5个）">
            <Select
              aria-label="笔记标签"
              mode="tags"
              value={draft.tags}
              onChange={(tags) => change({ tags: tags.slice(0, 5) })}
              tokenSeparators={[","]}
              placeholder="例如：环境配置、训练经验、论文笔记"
            />
          </Form.Item>
          <Tabs
            activeKey={editorTab}
            onChange={setEditorTab}
            items={[
              {
                key: "write",
                label: (
                  <>
                    {" "}
                    <EditOutlined /> 编写 Markdown
                  </>
                ),
                children: (
                  <>
                    <Upload
                      showUploadList={false}
                      accept="image/png,image/jpeg"
                      beforeUpload={selectImage}
                    >
                      <Button icon={<PictureOutlined />}>插入图片</Button>
                    </Upload>
                    <Text type="secondary" style={{ marginLeft: 12, fontSize: 12 }}>
                      PNG / JPEG，单张最多 10MB
                    </Text>
                    <Text
                      type="secondary"
                      style={{ display: "block", fontSize: 12, marginTop: 10 }}
                    >
                      图片缩放：<code>{'<img src="图片地址" width="50%" />'}</code>，也可用
                      width="300" 设置像素宽度，高度自动。
                    </Text>
                    <Input.TextArea
                      ref={bodyInput}
                      onSelect={captureCaret}
                      onKeyUp={captureCaret}
                      onClick={captureCaret}
                      onBlur={captureCaret}
                      disabled={saving || !!imageFile}
                      aria-label="笔记正文"
                      className="communityBodyInput"
                      value={draft.body}
                      onChange={(e) => change({ body: e.target.value })}
                      rows={15}
                      maxLength={200000}
                      placeholder={
                        "# 我遇到了什么问题\n\n## 原因与解决步骤\n\n可以记录代码、表格、实验数据和复现方法。"
                      }
                    />
                  </>
                ),
              },
              {
                key: "preview",
                label: (
                  <>
                    <EyeOutlined /> 预览
                  </>
                ),
                children: draft.body ? (
                  <MarkdownContent body={draft.body} />
                ) : (
                  <Empty description="编写正文后可在这里预览" />
                ),
              },
            ]}
          />
          <Form.Item label="谁可以看到这篇笔记">
            <Radio.Group
              value={draft.visibility}
              onChange={(e) => change({ visibility: e.target.value, publicConsent: false })}
            >
              <Radio value="PRIVATE">仅自己（私密草稿）</Radio>
              <Radio value="PUBLIC">所有已登录成员（公开笔记）</Radio>
            </Radio.Group>
          </Form.Item>
          {draft.visibility === "PUBLIC" && (
            <Alert
              type="info"
              showIcon
              message={
                <Checkbox
                  checked={draft.publicConsent}
                  onChange={(e) => change({ publicConsent: e.target.checked })}
                >
                  我确认正文和图片可向所有已登录成员公开
                </Checkbox>
              }
              description="仅分享编辑器中的内容。私人资料库、原文件和聊天不会自动附带公开。社区笔记不会自动进入公共知识库。"
            />
          )}
        </Form>
      </Modal>
      <CommunityImageEditor
        file={imageFile}
        onClose={() => {
          if (!restoreRange.current) restoreRange.current = { ...caret.current };
          setImageFile(null);
        }}
        onUploaded={insertImage}
        afterClose={imageClosed}
      />
      <Modal
        open={publishConfirm}
        title="确认公开发布"
        okText="确认发布"
        cancelText="继续编辑"
        confirmLoading={saving}
        onCancel={() => !saving && setPublishConfirm(false)}
        onOk={save}
      >
        <p>
          「{draft.title || "未填写标题"}
          」发布后，所有已登录成员都可以阅读正文和图片、评论及收藏。之后可撤回为私密草稿。
        </p>
        {!draft.publicConsent && (
          <Alert type="warning" message="请先在编辑器中勾选内容共享确认。" />
        )}
      </Modal>
      <Modal
        open={!!confirm}
        title={confirm?.title}
        okText="确认"
        cancelText="返回"
        confirmLoading={confirmBusy}
        onCancel={() => !confirmBusy && setConfirm(undefined)}
        onOk={runConfirm}
      >
        <p>{confirm?.description}</p>
      </Modal>
      <Modal open={!!member} title="社区成员" footer={null} onCancel={() => setMember(undefined)}>
        {member && (
          <div className="communityMember">
            {face(member)}
            <Title level={3}>{member.name}</Title>
            <Space wrap>
              <Tag>{member.posts ?? "—"} 篇公开笔记</Tag>
              <Tag>{member.followers ?? "—"} 位关注者</Tag>
              <Tag>关注 {member.followingCount ?? "—"} 人</Tag>
            </Space>
            <Space wrap>
              {member.id !== user.id && (
                <Button
                  type="primary"
                  loading={pending.has(`follow:${member.id}`)}
                  onClick={() => follow(member, !member.following)}
                  icon={<UserAddOutlined />}
                >
                  {member.following ? "取消关注" : "关注作者"}
                </Button>
              )}
              {/* 关注与好友关系分别管理，好友申请和私聊复用消息中心组件。 */}
              {member.id !== user.id && (
                <FriendActions
                  key={member.id}
                  peerId={member.id}
                  onChat={() => setMember(undefined)}
                />
              )}
              <Button
                onClick={() => {
                  setAuthor(member);
                  setParams({ tab: "latest" });
                  setMember(undefined);
                }}
              >
                查看公开笔记
              </Button>
            </Space>
            <Title level={5}>共同关注{common.length === 50 ? "（最多显示50人）" : ""}</Title>
            {common.length ? (
              <Space wrap>
                {common.map((m) => (
                  <Button key={m.id} onClick={() => profile(m)}>
                    {m.name}
                  </Button>
                ))}
              </Space>
            ) : (
              <Text type="secondary">暂时没有共同关注的成员</Text>
            )}
          </div>
        )}
      </Modal>
      <Modal
        open={members !== null}
        title="最近点赞的成员（最多50人）"
        footer={null}
        onCancel={() => setMembers(null)}
      >
        {members?.length ? (
          <Space wrap>
            {members.map((m) => (
              <Button
                key={m.id}
                onClick={() => {
                  setMembers(null);
                  void profile(m);
                }}
              >
                {m.name}
              </Button>
            ))}
          </Space>
        ) : (
          <Empty description="还没有点赞" />
        )}
      </Modal>
    </>
  );
}
