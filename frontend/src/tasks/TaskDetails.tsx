/**
 * 任务详情、尝试记录和实时事件展示。初始加载持久化状态，再用事件更新进度与输出。
 * 离开页面只清理订阅，重试与取消需显式调用业务接口。
 */
import { useEffect, useRef, useState } from "react";
import {
  Alert,
  Button,
  Drawer,
  Progress,
  Space,
  Spin,
  Tag,
  Timeline,
  Typography,
  message,
} from "antd";
import AnswerContent from "../ai/AnswerContent";
import Preview from "../library/Preview";
import type { Citation } from "../ai/types";
import { api } from "../api";
import {
  type TaskDetail,
  type TaskInput,
  type TaskSummary,
  colors,
  terminal,
  time,
  taskLabel,
  failureLabel,
} from "./tasks";
import { followTaskEvents, type StreamState } from "./sse";
const { Title, Text } = Typography;
const streamLabels: Record<StreamState, string> = {
  connecting: "正在连接实时进度",
  live: "实时进度已连接",
  reconnecting: "正在恢复实时连接",
  closed: "实时订阅已结束",
};
/**
 * 渲染TaskDetails组件；props来自父组件，状态变化触发React重新渲染，副作用通过Hook与外部服务同步。
 */
export default function TaskDetails({
  id,
  onClose,
  onCreated,
  onCancel,
  onUpdated,
}: {
  id: string;
  onClose: () => void;
  onCreated: (input: TaskInput) => void;
  onCancel: (task: TaskSummary) => void;
  onUpdated: () => void;
}) {
  const [citation, setCitation] = useState<Citation>();
  const [detail, setDetail] = useState<TaskDetail>();
  const [error, setError] = useState("");
  const [streamError, setStreamError] = useState("");
  const [state, setState] = useState<StreamState>("connecting");
  const [revision, setRevision] = useState(0),
    [retrying, setRetrying] = useState(false);
  const updated = useRef(onUpdated);
  updated.current = onUpdated;
  useEffect(() => {
    let active = true,
      done = false;
    let stop: (() => void) | undefined, timer: ReturnType<typeof setInterval> | undefined;
    let connection: StreamState = "connecting";
    /**
     * 读取当前页面/会话的数据，并维护加载与错误状态。
     */
    async function load() {
      const data = await api<TaskDetail>(`/ai/tasks/${id}`);
      if (active) {
        setDetail((previous) =>
          previous && previous.task.eventSeq > data.task.eventSeq ? previous : data,
        );
        setError("");
        done = terminal(data.task.status);
      }
      return data;
    }
    void load()
      .then((data) => {
        if (!active) return;
        if (terminal(data.task.status)) {
          setState("closed");
          return;
        }
        stop = followTaskEvents(id, {
          onState: (value) => {
            connection = value;
            if (active) {
              setState(value);
              if (value === "live") setStreamError("");
            }
          },
          onError: (value) => {
            if (active) setStreamError(value);
          },
          onEvent: (frame) => {
            const payload = JSON.parse(frame.data) as {
              task: TaskSummary;
              text?: string;
              result?: string | null;
              output?: string | null;
            };
            if (!payload.task || payload.task.id !== id)
              throw new Error("实时事件与当前任务不匹配");
            if (!active) return true;
            setDetail((previous) =>
              previous &&
              payload.task.eventSeq <= previous.task.eventSeq &&
              !["snapshot", "reset"].includes(frame.type)
                ? previous
                : previous
                  ? {
                      ...previous,
                      task: payload.task,
                      ...(Object.prototype.hasOwnProperty.call(payload, "result")
                        ? { result: payload.result ?? null }
                        : {}),
                      ...(Object.prototype.hasOwnProperty.call(payload, "output")
                        ? { output: payload.output ?? null }
                        : frame.type === "delta"
                          ? { output: (previous.output || "") + (payload.text || "") }
                          : {}),
                    }
                  : previous,
            );
            if (terminal(payload.task.status)) {
              // 回放中可能包含旧 FAILED 后的人工重试；先核对当前持久状态，再结束订阅。
              void load()
                .then((latest) => {
                  if (!active) return;
                  if (terminal(latest.task.status)) {
                    done = true;
                    if (timer) clearInterval(timer);
                    stop?.();
                    setState("closed");
                  }
                  updated.current();
                })
                .catch((error) => active && setError(error.message));
            }
          },
        });
        // 重连期间以低频详情读取兜底；浏览器关闭只关闭订阅，不发送取消请求。
        timer = setInterval(() => {
          if (active && !done && connection !== "live")
            void load().catch((error) => active && setError(error.message));
        }, 5000);
      })
      .catch((error) => active && setError(error.message));
    return () => {
      active = false;
      stop?.();
      if (timer) clearInterval(timer);
    };
  }, [id, revision]);
  const task = detail?.task;
  async function retry() {
    if (!task) return;
    setRetrying(true);
    try {
      await api(`/ai/tasks/${id}/retry`, {
        method: "POST",
        body: JSON.stringify({ runVersion: task.runVersion }),
      });
      setRevision((value) => value + 1);
      updated.current();
      message.success("重试已安排，不重复计入每日次数");
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setRetrying(false);
    }
  }
  return (
    <Drawer
      open
      onClose={onClose}
      width="min(760px,100vw)"
      title="任务详情"
      rootClassName="taskDetailDrawer"
    >
      {error && (
        <Alert
          type="error"
          showIcon
          message={error}
          action={<Button onClick={() => setRevision((value) => value + 1)}>重试加载</Button>}
          style={{ marginBottom: 16 }}
        />
      )}
      {!detail ? (
        <Spin />
      ) : (
        <>
          <Space wrap>
            <Tag color={detail.mock ? "gold" : "blue"}>
              {task?.taskType === "INDEX_DOCUMENT"
                ? "文档索引"
                : detail.modelInfo?.mode === "TEMPLATE"
                  ? "本地模板报告"
                  : detail.modelInfo?.mode === "SYSTEM"
                    ? "资料范围提示"
                    : detail.mock
                      ? "模拟执行"
                      : detail.modelInfo?.model || "AI 分析"}
            </Tag>
            <Tag color={colors[task!.status]}>{taskLabel(task!)}</Tag>
            {task?.taskType === "RESEARCH_REPORT" && task.status === "SUCCEEDED" && (
              <Button type="link" href={`/research?report=${encodeURIComponent(task.id)}`}>
                查看科研报告
              </Button>
            )}
            <Tag>
              第 {task!.attempt} / {task!.maxAttempts} 次尝试
            </Tag>
            <Tag color={state === "live" ? "green" : "default"}>{streamLabels[state]}</Tag>
          </Space>
          {streamError && !terminal(task!.status) && (
            <Alert
              type="warning"
              message={streamError}
              description="重新连接会续接事件，不会重新创建任务。"
              style={{ marginTop: 12 }}
            />
          )}
          <Title level={3}>{task!.title}</Title>
          <Text type="secondary" copyable={{ text: id }}>
            任务编号：{id}
          </Text>
          <Progress
            percent={task!.progress}
            status={
              task!.status === "FAILED"
                ? "exception"
                : task!.status === "SUCCEEDED"
                  ? "success"
                  : "normal"
            }
          />
          <div className="taskTimestamps">
            <span>受理：{time(task!.createdAt)}</span>
            <span>开始：{time(task!.startedAt)}</span>
            <span>结束：{time(task!.finishedAt)}</span>
          </div>
          {task!.status === "RETRY_WAIT" && (
            <Alert
              type="info"
              showIcon
              message={
                task!.step === "WAITING_SLOT" ? "正在等待运行资源" : "暂时未能完成，已安排重试"
              }
              description={`${failureLabel(task!.errorCode)}；预计 ${time(task!.nextRetryAt)} 后继续，不重复计入每日次数。`}
              style={{ marginBottom: 16 }}
            />
          )}
          <Space wrap>
            {!terminal(task!.status) && (
              <Button
                danger
                disabled={task!.status === "CANCEL_REQUESTED"}
                onClick={() => onCancel(task!)}
              >
                {task!.status === "CANCEL_REQUESTED" ? "正在取消" : "取消任务"}
              </Button>
            )}
            {task!.status === "FAILED" && task!.admitted && task!.attempt < task!.maxAttempts && (
              <Button type="primary" loading={retrying} onClick={retry}>
                重试任务
              </Button>
            )}
          </Space>
          <section className="taskDetailSection">
            <Title level={5}>任务输入</Title>
            <div className="taskPrompt">{detail.prompt}</div>
          </section>
          {detail.output && (detail.mock || !terminal(task!.status)) && (
            <section className="taskDetailSection">
              <Title level={5}>{detail.mock ? "模拟执行记录" : "执行记录"}</Title>
              <pre className="taskLiveOutput">{detail.output}</pre>
            </section>
          )}
          <section className="taskDetailSection">
            <Title level={5}>执行结果</Title>
            {task!.status === "SUCCEEDED" ? (
              <AnswerContent
                text={detail.result || ""}
                citations={detail.citations || []}
                onCitation={setCitation}
                coverage={detail.modelInfo?.retrieval}
              />
            ) : task!.status === "FAILED" ? (
              <Alert
                type="error"
                showIcon
                message={
                  task!.admitted
                    ? detail.mock
                      ? "模拟任务执行失败"
                      : "任务执行失败"
                    : "任务未受理"
                }
                description={`${failureLabel(task!.errorCode)}。${task!.admitted ? (task!.attempt >= task!.maxAttempts ? "已达到本任务的尝试上限，可按需新建任务。" : "可重试此任务，或使用相同输入新建任务。") : "本次没有计入已用次数，请按需重新提交。"}`}
              />
            ) : task!.status === "CANCELLED" ? (
              <Alert
                type="info"
                showIcon
                message="任务已取消"
                description={
                  task!.taskType === "INDEX_DOCUMENT"
                    ? "已停止后续索引执行，索引任务不限每日次数。"
                    : task!.admitted
                      ? "已停止后续执行，本次受理仍计入当日次数。"
                      : "提交已取消，尚未受理，不计入当日次数。"
                }
              />
            ) : (
              <Text type="secondary">
                {task!.status === "CREATED"
                  ? task!.taskType === "INDEX_DOCUMENT"
                    ? "正在确认索引任务受理结果，确认后进入排队。"
                    : "正在确认额度与受理结果，确认后才会执行。"
                  : "任务会在后台继续，已保存的进度和结果可刷新恢复。"}
              </Text>
            )}
          </section>
          {detail.attempts.length > 0 && (
            <section className="taskDetailSection">
              <Title level={5}>尝试记录</Title>
              <Timeline
                items={detail.attempts.map((attempt) => ({
                  color:
                    attempt.status === "FAILED"
                      ? "red"
                      : attempt.status === "SUCCEEDED"
                        ? "green"
                        : "blue",
                  children: (
                    <>
                      <Text>
                        第 {attempt.attempt} 次 ·{" "}
                        {attempt.status === "RUNNING"
                          ? "执行中"
                          : attempt.status === "SUCCEEDED"
                            ? "已完成"
                            : attempt.status === "CANCELLED"
                              ? "已取消"
                              : "未完成"}
                      </Text>
                      <br />
                      <Text type="secondary">
                        {time(attempt.startedAt)} · {failureLabel(attempt.errorCode)}
                      </Text>
                    </>
                  ),
                }))}
              />
            </section>
          )}
          {terminal(task!.status) && task!.taskType === "MOCK" && (
            <Button
              onClick={() =>
                onCreated({
                  title: task!.title!,
                  prompt: detail.prompt,
                  scenario: task!.scenario!,
                  durationSeconds: task!.durationSeconds!,
                })
              }
            >
              用相同内容新建
            </Button>
          )}
        </>
      )}
      {citation && (
        <Preview
          id={citation.documentId}
          initialPage={citation.page || undefined}
          initialAnchor={citation.anchor}
          onClose={() => setCitation(undefined)}
        />
      )}
    </Drawer>
  );
}
