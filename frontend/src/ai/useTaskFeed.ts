/**
 * 复用后台任务订阅的 Hook。先加载持久化详情，再跟踪任务事件；组件离开时清理订阅。
 * SSE 断开不等于任务取消，取消需要显式业务请求。
 */
import { useEffect, useState } from "react";
import { api, ApiError } from "../api";
import { type TaskDetail, type TaskSummary, terminal } from "../tasks/tasks";
import { followTaskEvents, type StreamState } from "../tasks/sse";
/**
 * 封装可复用状态和副作用；依赖变化重新同步，卸载时执行清理。
 */
export function useTaskFeed(id: string) {
  const [detail, setDetail] = useState<TaskDetail>(),
    [state, setState] = useState<StreamState>("connecting"),
    [error, setError] = useState("");
  useEffect(() => {
    let active = true,
      done = false,
      loadingFinal = false,
      current: StreamState = "connecting";
    let stop: (() => void) | undefined;
    let timer: ReturnType<typeof setInterval> | undefined;
    const fail = (e: Error) => {
      if (active) {
        if (e instanceof ApiError && [404, 410].includes(e.status)) setDetail(undefined);
        setError(e.message);
      }
    };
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
            current = value;
            if (active) setState(value);
          },
          onError: (text) => active && setError(text),
          onEvent: (frame) => {
            const payload = JSON.parse(frame.data) as {
              task: TaskSummary;
              text?: string;
              result?: string;
              output?: string;
            };
            if (!active) return true;
            if (payload.task.id !== id) throw new Error("任务事件不匹配");
            setDetail((previous) =>
              !previous ||
              (payload.task.eventSeq <= previous.task.eventSeq &&
                !["snapshot", "reset"].includes(frame.type))
                ? previous
                : {
                    ...previous,
                    task: payload.task,
                    ...(Object.hasOwn(payload, "result") ? { result: payload.result || null } : {}),
                    ...(Object.hasOwn(payload, "output")
                      ? { output: payload.output || null }
                      : frame.type === "delta"
                        ? { output: (previous.output || "") + (payload.text || "") }
                        : {}),
                  },
            );
            if (terminal(payload.task.status) && !loadingFinal) {
              loadingFinal = true;
              void load()
                .then((latest) => {
                  if (active && terminal(latest.task.status)) {
                    stop?.();
                    if (timer) clearInterval(timer);
                    setState("closed");
                  }
                })
                .catch(fail)
                .finally(() => {
                  loadingFinal = false;
                });
            }
          },
        });
        timer = setInterval(() => {
          if (active && !done && current !== "live") void load().catch(fail);
        }, 5000);
      })
      .catch(fail);
    return () => {
      active = false;
      stop?.();
      if (timer) clearInterval(timer);
    };
  }, [id]);
  return { detail, state, error };
}
