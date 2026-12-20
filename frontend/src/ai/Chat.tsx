/**
 * 资料问答页面：加载会话、选中文档、建立索引和发送问题。任务结果通过 useTaskFeed 更新，历史轮次可从服务端恢复。
 * 问题与资料选择是本轮请求的输入，资料可见性和有效版本由后端再次确认；模型发送授权需要显式确认。
 */
import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Button,
  Card,
  Checkbox,
  Empty,
  Input,
  Modal,
  Select,
  Space,
  Spin,
  Tag,
  Typography,
  message,
} from "antd";
import {
  SendOutlined,
  PlusOutlined,
  FileSearchOutlined,
  StopOutlined,
  DeleteOutlined,
} from "@ant-design/icons";
import { api } from "../api";
import { terminal, taskLabel, failureLabel, type TaskDetail } from "../tasks/tasks";
import Preview from "../library/Preview";
import AnswerContent from "./AnswerContent";
import { useTaskFeed } from "./useTaskFeed";
import { type AiDocument, type Citation, indexLabel } from "./types";
const { Title, Text } = Typography;
type Settings = {
  mode: string;
  model: string;
  provider: string;
  profileName: string;
  embedding: string;
  embeddingExternal: boolean;
  dailyChatLimit: number;
  chatUsed: number;
};
type Turn = { question: string; taskId: string; unavailable?: boolean; detail?: TaskDetail };
/**
 * 渲染Answer组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
function Answer({
  id,
  onCitation,
  onFinished,
}: {
  id: string;
  onCitation: (c: Citation) => void;
  onFinished: () => void;
}) {
  const { detail, state, error } = useTaskFeed(id);
  const notified = useRef(false);
  useEffect(() => {
    if (detail && terminal(detail.task.status) && !notified.current) {
      notified.current = true;
      onFinished();
    }
  }, [detail, onFinished]);
  /**
   * 发起显式取消请求，最终是否取消以服务端状态为准。
   */
  async function cancel() {
    try {
      await api(`/ai/tasks/${id}/cancel`, { method: "POST" });
      message.info("已请求停止生成");
    } catch (e) {
      message.error((e as Error).message);
    }
  }
  if (error && !detail) return <Alert type="warning" showIcon message={error} />;
  if (!detail) return <Spin size="small" />;
  const task = detail.task,
    text = task.status === "SUCCEEDED" ? detail.result || "" : detail.output || "";
  return (
    <section className="chatAnswer" data-task-id={id}>
      <Space wrap size={6}>
        <Tag color={detail.mock ? "gold" : "blue"}>
          {detail.modelInfo?.mode === "SYSTEM"
            ? "资料范围提示"
            : detail.mock
              ? "模拟模式"
              : detail.modelInfo?.model || "资料问答"}
        </Tag>
        <Text type="secondary">
          {taskLabel(task)}
          {task.attempt > 1 ? ` · 第 ${task.attempt} 次尝试` : ""}
          {state === "reconnecting" ? " · 正在续接" : ""}
        </Text>
      </Space>
      {error && !terminal(task.status) && <Text type="secondary">{error}</Text>}
      {text ? (
        <AnswerContent
          text={text}
          citations={detail.citations || []}
          onCitation={onCitation}
          coverage={detail.modelInfo?.retrieval}
        />
      ) : (
        !terminal(task.status) && (
          <p className="chatThinking">正在检索所选资料，回答会保存在当前会话中…</p>
        )
      )}
      {task.status === "FAILED" && (
        <Alert
          type="error"
          showIcon
          message="回答未完成"
          description={failureLabel(task.errorCode)}
        />
      )}
      {task.status === "CANCELLED" && (
        <Text type="secondary">已停止生成。已产生的模型费用以厂商实际计费为准。</Text>
      )}
      {!terminal(task.status) && (
        <Button
          size="small"
          icon={<StopOutlined />}
          aria-label="停止生成"
          onClick={cancel}
          disabled={task.status === "CANCEL_REQUESTED"}
        >
          停止生成
        </Button>
      )}
      {terminal(task.status) && (
        <Text className="aiAnswerNote" type="secondary">
          引用定位到检索片段，结论仍需结合原文核查。
        </Text>
      )}
    </section>
  );
}
/**
 * 渲染Chat组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function Chat() {
  const [settings, setSettings] = useState<Settings>(),
    [documents, setDocuments] = useState<AiDocument[]>([]),
    [scope, setScope] = useState(
      new URLSearchParams(location.search).get("scope") === "public" ? "public" : "private",
    );
  const [conversations, setConversations] = useState<{ id: string; title: string }[]>([]),
    [conversation, setConversation] = useState<string>(),
    [turns, setTurns] = useState<Turn[]>([]);
  const [selected, setSelected] = useState<number[]>([]),
    [question, setQuestion] = useState(""),
    [consent, setConsent] = useState(false),
    [mock, setMock] = useState(false);
  const [error, setError] = useState(""),
    [sending, setSending] = useState(false),
    [refresh, setRefresh] = useState(0),
    [indexing, setIndexing] = useState<number>();
  const [citation, setCitation] = useState<Citation>(),
    [analysis, setAnalysis] = useState<string>();
  const initialDocument = useRef(false);
  const skipLoad = useRef(new Set<string>());
  const indexIntents = useRef(new Map<number, { revision: number; key: string }>());
  const intent = useRef<{ key: string; signature: string }>();
  const chatScroll = useRef<HTMLDivElement>(null);
  useEffect(() => {
    let active = true;
    async function load() {
      try {
        const [s, d, c] = await Promise.all([
          api<Settings>("/ai/settings"),
          api<AiDocument[]>(`/ai/documents?scope=${scope}`),
          api<{ id: string; title: string }[]>("/chat/conversations"),
        ]);
        if (active) {
          setSettings(s);
          setDocuments(d);
          setConversations(c);
        }
      } catch (e) {
        if (active) setError((e as Error).message);
      }
    }
    void load();
    const timer = setInterval(load, 4000);
    return () => {
      active = false;
      clearInterval(timer);
    };
  }, [scope, refresh]);
  useEffect(() => {
    if (!conversation) {
      setTurns([]);
      return;
    }
    if (skipLoad.current.delete(conversation)) return;
    let active = true;
    api<{ turns: Turn[] }>(`/chat/conversations/${conversation}`)
      .then((data) => {
        if (active) setTurns(data.turns);
      })
      .catch((e) => active && setError(e.message));
    return () => {
      active = false;
    };
  }, [conversation]);
  useEffect(() => {
    const id = Number(new URLSearchParams(location.search).get("document"));
    if (
      !initialDocument.current &&
      id &&
      documents.some((d) => d.id === id && d.indexStatus === "READY")
    ) {
      initialDocument.current = true;
      setSelected([id]);
    }
  }, [documents]);
  const real = settings?.mode === "REAL" && !mock;
  const busy =
    sending || turns.some((t) => !t.unavailable && (!t.detail || !terminal(t.detail.task.status)));
  /**
   * 加载选中会话和历史轮次。
   */
  async function openConversation(id?: string) {
    if (!id) {
      try {
        const c = await api<{ id: string }>("/chat/conversations", { method: "POST" });
        skipLoad.current.add(c.id);
        setTurns([]);
        setConversation(c.id);
        setRefresh((v) => v + 1);
      } catch (e) {
        setError((e as Error).message);
      }
    } else setConversation(id);
    setError("");
    intent.current = undefined;
  }
  /**
   * 确认后删除当前用户的会话并刷新会话列表。
   */
  async function removeConversation(id: string) {
    Modal.confirm({
      title: "删除这段对话？",
      content: "将隐藏对话及回答，并停止其中尚未完成的任务。",
      okText: "删除对话",
      cancelText: "取消",
      okButtonProps: { danger: true },
      onOk: async () => {
        await api(`/chat/conversations/${id}`, { method: "DELETE" });
        if (conversation === id) setConversation(undefined);
        setRefresh((v) => v + 1);
      },
    });
  }
  /**
   * 请求为当前资料建立或更新索引。
   */
  async function index(doc: AiDocument) {
    const run = async () => {
      setIndexing(doc.id);
      try {
        let intent = indexIntents.current.get(doc.id);
        if (!intent || intent.revision !== doc.revision) {
          intent = { revision: doc.revision, key: crypto.randomUUID() };
          indexIntents.current.set(doc.id, intent);
        }
        await api(`/documents/${doc.id}/index`, {
          method: "POST",
          headers: { "Idempotency-Key": intent.key },
          body: JSON.stringify({ externalConsent: settings?.embeddingExternal || false }),
        });
        indexIntents.current.delete(doc.id);
        setRefresh((v) => v + 1);
        message.success("索引任务已受理，可在任务中心查看进度");
      } catch (e) {
        message.error((e as Error).message);
      } finally {
        setIndexing(undefined);
      }
    };
    Modal.confirm({
      title: "建立文档索引？",
      content: `${settings?.embeddingExternal ? "该文档文本将发送到当前 Embedding 厂商。" : "文档将在本机解析与向量化。"}文档索引不限每日次数，提交后在后台按资源情况排队。`,
      okText: "建立索引",
      cancelText: "取消",
      onOk: run,
    });
  }
  /**
   * 执行当前发送操作，并更新倒计时或消息状态。
   */
  async function send(isAnalysis = false) {
    if (!question.trim() || !selected.length) {
      setError("请先选择已完成索引的文档，并输入问题。");
      return;
    }
    if ((real || settings?.embeddingExternal) && !consent) {
      setError("请先确认允许将所选资料片段和问题发送至当前模型服务。");
      return;
    }
    setSending(true);
    setError("");
    try {
      let cid = conversation;
      if (!isAnalysis && !cid) {
        cid = (await api<{ id: string }>("/chat/conversations", { method: "POST" })).id;
        skipLoad.current.add(cid);
        setConversation(cid);
      }
      const body = {
        question: question.trim(),
        documentIds: selected,
        externalConsent: consent,
        mock,
        ...(!isAnalysis ? { conversationId: cid } : {}),
      };
      const signature = JSON.stringify({ isAnalysis, ...body });
      if (!intent.current || intent.current.signature !== signature)
        intent.current = { key: crypto.randomUUID(), signature };
      const result = await api<{ task: TaskDetail["task"] }>(
        isAnalysis ? "/ai/analyze" : "/chat/messages",
        {
          method: "POST",
          headers: { "Idempotency-Key": intent.current.key },
          body: JSON.stringify(body),
        },
      );
      if (isAnalysis) {
        setAnalysis(result.task.id);
        message.success("多文档分析已受理，关闭页面也会继续");
      } else
        setTurns((previous) =>
          previous.some((t) => t.taskId === result.task.id)
            ? previous
            : [...previous, { question: body.question, taskId: result.task.id }],
        );
      setQuestion("");
      intent.current = undefined;
      setRefresh((v) => v + 1);
      requestAnimationFrame(() =>
        chatScroll.current?.scrollTo({ top: chatScroll.current.scrollHeight, behavior: "smooth" }),
      );
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setSending(false);
    }
  }
  const onFinished = () => {
    setRefresh((v) => v + 1);
    if (conversation)
      void api<{ turns: Turn[] }>(`/chat/conversations/${conversation}`)
        .then((data) => setTurns(data.turns))
        .catch(() => {});
  };
  return (
    <>
      <div className="pageHead">
        <div>
          <div className="eyebrow">EVIDENCE FIRST</div>
          <Title level={2}>AI 科研问答</Title>
          <Text type="secondary">带着问题阅读资料，让每个结论有迹可循</Text>
        </div>
        <Tag color={real ? "blue" : "gold"}>
          {real ? settings?.model : "模拟模式 · 不调用对话模型"}
        </Tag>
      </div>
      <div className="chatLayout">
        <aside className="chatSidebar">
          <Card
            size="small"
            title="我的对话"
            extra={
              <Button
                size="small"
                type="text"
                icon={<PlusOutlined />}
                onClick={() => openConversation()}
                aria-label="新建对话"
              />
            }
          >
            <div className="conversationList">
              {conversations.length ? (
                conversations.map((c) => (
                  <div
                    key={c.id}
                    className={
                      c.id === conversation ? "conversationRow selected" : "conversationRow"
                    }
                  >
                    <Button type="text" onClick={() => openConversation(c.id)} title={c.title}>
                      {c.title}
                    </Button>
                    <Button
                      type="text"
                      size="small"
                      icon={<DeleteOutlined />}
                      onClick={() => removeConversation(c.id)}
                      aria-label={`删除对话 ${c.title}`}
                    />
                  </div>
                ))
              ) : (
                <Text type="secondary">发送第一个问题后开始记录</Text>
              )}
            </div>
          </Card>
          <Card size="small" title="检索范围">
            <Select
              aria-label="知识范围"
              value={scope}
              onChange={(value) => {
                setScope(value);
                setSelected([]);
              }}
              options={[
                { value: "private", label: "我的文档" },
                { value: "public", label: "公共知识库" },
              ]}
              style={{ width: "100%", marginBottom: 12 }}
            />
            <Text type="secondary">最多选择 10 份已索引资料</Text>
            <div className="chatDocumentList">
              {documents.length ? (
                documents.map((d) => (
                  <div className="chatDocument" key={d.id}>
                    <Checkbox
                      checked={selected.includes(d.id)}
                      disabled={
                        d.indexStatus !== "READY" ||
                        (!selected.includes(d.id) && selected.length >= 10)
                      }
                      onChange={(e) =>
                        setSelected((ids) =>
                          e.target.checked ? [...ids, d.id] : ids.filter((id) => id !== d.id),
                        )
                      }
                    >
                      <span title={d.title}>{d.title}</span>
                    </Checkbox>
                    <div className="chatDocumentStatus">
                      <Text
                        type="secondary"
                        title={
                          d.indexInfo?.sourceComplete
                            ? `原文完整性已校验 · ${d.indexInfo.sourceCharacters?.toLocaleString()} 字符 · ${d.indexInfo.sourceSections} 个原始章节`
                            : undefined
                        }
                      >
                        {d.indexStatus === "READY" && d.indexInfo?.sourceComplete
                          ? "全文已入库"
                          : indexLabel(d.indexStatus)}
                      </Text>
                      {d.canIndex && !["QUEUED", "INDEXING"].includes(d.indexStatus) && (
                        <Button
                          type="link"
                          size="small"
                          loading={indexing === d.id}
                          onClick={() => index(d)}
                        >
                          {d.indexStatus === "READY" ? "重新索引" : "建立索引"}
                        </Button>
                      )}
                    </div>
                  </div>
                ))
              ) : (
                <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} description="请先在资料库上传文档" />
              )}
            </div>
            <Text type="secondary">Embedding：{settings?.embedding || "加载中"}</Text>
          </Card>
        </aside>
        <Card className="chatMain" bodyStyle={{ padding: 0 }}>
          <div className="chatMessages" ref={chatScroll} aria-live="polite">
            {turns.length ? (
              turns.map((turn) => (
                <div className="chatTurn" key={turn.taskId}>
                  <div className="chatQuestion">
                    <Text strong>我的问题</Text>
                    <p>{turn.question}</p>
                  </div>
                  {turn.unavailable ? (
                    <Alert
                      type="warning"
                      message="引用资料已变更或不可访问，请重新选择资料提问。"
                    />
                  ) : (
                    <Answer id={turn.taskId} onCitation={setCitation} onFinished={onFinished} />
                  )}
                </div>
              ))
            ) : (
              <div className="chatWelcome">
                <FileSearchOutlined />
                <Title level={3}>从你的资料中寻找答案</Title>
                <Text type="secondary">
                  选择文档并建立索引后，可以概述内容、解释技术细节、核对数据或比较资料。
                  <br />
                  信息缺失时会明确说明，引用可以直接打开原文。
                </Text>
              </div>
            )}
          </div>
          <div className="chatComposer">
            {error && (
              <Alert
                type="warning"
                showIcon
                message={error}
                closable
                onClose={() => setError("")}
                style={{ marginBottom: 12 }}
              />
            )}
            <Input.TextArea
              aria-label="科研问题"
              placeholder="例如：这份资料主要讲什么？其中 Vue 和 React 如何通信？"
              value={question}
              onChange={(e) => setQuestion(e.target.value)}
              maxLength={4000}
              autoSize={{ minRows: 3, maxRows: 7 }}
            />
            <div className="chatSendRow">
              <Space wrap>
                <Select
                  aria-label="回答模式"
                  size="small"
                  value={mock ? "MOCK" : "AUTO"}
                  onChange={(v) => setMock(v === "MOCK")}
                  options={[
                    {
                      value: "AUTO",
                      label:
                        settings?.mode === "REAL"
                          ? `真实模型 · ${settings.model}`
                          : "当前无模型 · 模拟演示",
                    },
                    { value: "MOCK", label: "仅检索演示（无模型费用）" },
                  ]}
                />
                <Text type="secondary">已选 {selected.length} 份资料</Text>
              </Space>
              <Space>
                <Button
                  icon={<FileSearchOutlined />}
                  aria-label="多文档分析"
                  disabled={sending || selected.length < 2 || !question.trim()}
                  onClick={() => send(true)}
                >
                  多文档分析
                </Button>
                <Button
                  type="primary"
                  icon={<SendOutlined />}
                  aria-label="发送问题"
                  loading={sending}
                  disabled={!question.trim() || !selected.length || busy}
                  onClick={() => send()}
                >
                  发送问题
                </Button>
              </Space>
            </div>
            {(real || settings?.embeddingExternal) && (
              <Checkbox checked={consent} onChange={(e) => setConsent(e.target.checked)}>
                允许将所选资料片段、当前问题及同一会话必要上下文发送至 {settings?.profileName}。
              </Checkbox>
            )}
            <Text className="chatLimit" type="secondary">
              问答每日 {settings?.dailyChatLimit ?? 100} 轮，已用 {settings?.chatUsed ?? 0}{" "}
              轮。文档索引不限次数，多文档分析计入后台任务额度。
            </Text>
          </div>
        </Card>
      </div>
      {analysis && (
        <Modal
          open
          title="多文档分析"
          footer={null}
          onCancel={() => setAnalysis(undefined)}
          width={850}
          destroyOnClose
        >
          <Text type="secondary">分析会在后台继续，也可到任务中心查看。</Text>
          <Answer id={analysis} onCitation={setCitation} onFinished={() => {}} />
        </Modal>
      )}
      {citation && (
        <Preview
          key={`${citation.documentId}-${citation.code}`}
          id={citation.documentId}
          initialPage={citation.page || undefined}
          initialAnchor={citation.anchor}
          onClose={() => setCitation(undefined)}
        />
      )}
    </>
  );
}
