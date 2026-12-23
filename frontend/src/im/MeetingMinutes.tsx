import { useEffect, useRef, useState } from "react";
import { Alert, Button, Modal, Space, Spin, Tag, Typography, message } from "antd";
import {
  AudioOutlined,
  PauseOutlined,
  PlayCircleOutlined,
  FileTextOutlined,
  DownloadOutlined,
} from "@ant-design/icons";
import ReactMarkdown from "react-markdown";
import remarkGfm from "remark-gfm";
import { api } from "../api";
import { IM_CHANGED, imChanged } from "./types";

export type MinutesState =
  "RECORDING" | "PAUSED" | "FINALIZING" | "SUMMARIZING" | "READY" | "FAILED";
export type MinutesStatus = {
  state: MinutesState;
  segmentId: number | null;
  segmentStartedMs: number | null;
  serverNow: number;
  myConsent: boolean;
};
type Line = { userId: number; speaker: string; startMs: number; endMs: number; text: string };
type Segment = { id: number; startedMs: number; endedMs: number | null };
type MeetingDetail = {
  callId: number;
  state: MinutesState;
  startedMs: number;
  summary: string | null;
  error: string | null;
  canRetry: boolean;
  segments: Segment[];
  transcript: Line[];
  progress: Partial<Record<"PENDING" | "PROCESSING" | "DONE" | "FAILED", number>>;
  participants: { id: number; name: string }[];
};
const { Text, Title } = Typography;
const stateText: Record<MinutesState, string> = {
  RECORDING: "纪要记录中",
  PAUSED: "纪要已暂停",
  FINALIZING: "整理录音片段",
  SUMMARIZING: "AI 正在生成总结",
  READY: "纪要已完成",
  FAILED: "纪要待重试",
};

function stamp(ms: number) {
  const seconds = Math.max(0, Math.floor(ms / 1000));
  return [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60]
    .map((n) => String(n).padStart(2, "0"))
    .join(":");
}

/**
 * 复用通话已经取得的本人麦克风，而不监听其他浏览器的远端音轨。
 * 每段 MediaRecorder 都生成可以独立解码的文件，暂停、静音、离开时立即停止收集。
 * 通过独立的片段编号进行网络补传，不中断正在建立的 WebRTC 通话。
 */
export function useMeetingRecorder(
  callId: number | undefined,
  status: MinutesStatus | null | undefined,
  stream: MediaStream | undefined,
  clientId: string,
  muted: boolean,
) {
  const [problem, setProblem] = useState("");
  const [capturing, setCapturing] = useState(false);
  const clockOffset = useRef(0);
  const lastServerNow = useRef<number>();
  if (status && status.serverNow !== lastServerNow.current) {
    clockOffset.current = status.serverNow - Date.now();
    lastServerNow.current = status.serverNow;
  }
  const segmentId = status?.state === "RECORDING" && status.myConsent ? status.segmentId : null;

  useEffect(() => {
    if (!callId || !segmentId || !stream || muted) {
      setCapturing(false);
      return;
    }
    if (typeof MediaRecorder === "undefined") {
      setProblem("当前浏览器不支持纪要音频录制");
      return;
    }
    let stopped = false;
    let recorder: MediaRecorder | undefined;
    let timer: number | undefined;
    let startedMs = 0;
    let endedMs = 0;
    const supported = ["audio/webm;codecs=opus", "audio/ogg;codecs=opus", "audio/mp4"].find(
      (mime) => MediaRecorder.isTypeSupported(mime),
    );
    const serverTime = () => Date.now() + clockOffset.current;

    async function upload(blob: Blob, start: number, end: number) {
      if (blob.size === 0 || end - start < 100) return;
      const key = crypto.randomUUID();
      for (let i = 0; i < 3; i++) {
        const form = new FormData();
        form.append("segmentId", String(segmentId));
        form.append("clientId", clientId);
        form.append("chunkKey", key);
        form.append("startedMs", String(start));
        form.append("endedMs", String(end));
        form.append("file", blob, "audio-part");
        try {
          await api(`/im/calls/${callId}/minutes/audio`, { method: "POST", body: form });
          if (!stopped) setProblem("");
          return;
        } catch (error) {
          // 录制结束或拒绝授权属于业务状态变化，不需要重复上传。
          const code = (error as { status?: number }).status;
          if (code === 400 || code === 403 || code === 404 || code === 409) return;
          if (i < 2) await new Promise((resolve) => window.setTimeout(resolve, 700 * (i + 1)));
        }
      }
      if (!stopped) setProblem("部分录音上传失败，请检查网络");
    }

    function stopPart() {
      if (!recorder || recorder.state !== "recording") return;
      endedMs = serverTime();
      recorder.stop();
    }

    function begin() {
      if (stopped) return;
      const chunks: Blob[] = [];
      try {
        const current = new MediaRecorder(stream!, supported ? { mimeType: supported } : undefined);
        recorder = current;
        current.ondataavailable = (event) => {
          if (event.data.size) chunks.push(event.data);
        };
        current.onstop = () => {
          window.clearTimeout(timer);
          const end = endedMs || serverTime();
          const start = startedMs;
          void upload(new Blob(chunks, { type: current.mimeType || "audio/webm" }), start, end);
          if (!stopped) begin();
        };
        current.onerror = () => {
          stopped = true;
          window.clearTimeout(timer);
          setCapturing(false);
          setProblem("纪要录音失败，请暂停后继续尝试");
        };
        startedMs = serverTime();
        endedMs = 0;
        current.start();
        setCapturing(true);
        // 较短的独立切片可以及时提交识别，降低发言后等待整段录音结束的延迟。
        timer = window.setTimeout(stopPart, 6000);
      } catch {
        stopped = true;
        setCapturing(false);
        setProblem("浏览器无法启动纪要录音");
      }
    }

    begin();
    return () => {
      stopped = true;
      window.clearTimeout(timer);
      stopPart();
      setCapturing(false);
    };
  }, [callId, segmentId, stream, clientId, muted]);

  return { capturing, problem };
}

/** 通话窗口中的纪要控制入口仅由发起者操作，参会者可选择是否贡献自己的语音。 */
export function MeetingControls({
  callId,
  clientId,
  host,
  status,
  capture,
  onUpdate,
  onOpen,
}: {
  callId: number;
  clientId: string;
  host: boolean;
  status?: MinutesStatus | null;
  capture: { capturing: boolean; problem: string };
  onUpdate: (status: MinutesStatus) => void;
  onOpen: () => void;
}) {
  const [busy, setBusy] = useState(false);

  async function control(action: "START" | "PAUSE" | "RESUME") {
    setBusy(true);
    try {
      const updated = await api<MinutesStatus>(`/im/calls/${callId}/minutes/control`, {
        method: "POST",
        body: JSON.stringify({ clientId, action }),
      });
      onUpdate(updated);
      imChanged();
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function consent(allowed: boolean) {
    setBusy(true);
    try {
      const updated = await api<MinutesStatus>(`/im/calls/${callId}/minutes/consent`, {
        method: "POST",
        body: JSON.stringify({ clientId, allowed }),
      });
      onUpdate(updated);
      imChanged();
    } catch (error) {
      message.error((error as Error).message);
    } finally {
      setBusy(false);
    }
  }

  function start() {
    Modal.confirm({
      zIndex: 1350,
      title: "开启 AI 会议纪要？",
      content:
        "参会成员会看到纪要记录提示，并可授权本人的声音用于本地语音转写。会议结束后，文字将由已配置的 AI 模型生成摘要及待办事项。",
      okText: "开始纪要",
      cancelText: "取消",
      onOk: () => control("START"),
    });
  }

  if (!status)
    return host ? (
      <Button icon={<FileTextOutlined />} onClick={start} loading={busy}>
        开始 AI 纪要
      </Button>
    ) : null;

  return (
    <div className="imMeetingControls">
      <div className="imMeetingHeader">
        <Tag color={status.state === "RECORDING" ? "red" : "blue"}>{stateText[status.state]}</Tag>
        {status.state === "RECORDING" && status.myConsent && (
          <Text type="secondary">
            {capture.capturing ? "本人语音记录中" : "本人语音未采集（静音或设备中断）"}
          </Text>
        )}
      </div>
      {status.state === "RECORDING" && !status.myConsent && (
        <Alert type="info" showIcon message="发起者已开启 AI 纪要，授权后仅记录你的麦克风声音。" />
      )}
      {capture.problem && <Alert type="warning" showIcon message={capture.problem} />}
      <Space wrap>
        {host && status.state === "RECORDING" && (
          <Button icon={<PauseOutlined />} loading={busy} onClick={() => void control("PAUSE")}>
            暂停纪要
          </Button>
        )}
        {host && status.state === "PAUSED" && (
          <Button
            type="primary"
            icon={<PlayCircleOutlined />}
            loading={busy}
            onClick={() => void control("RESUME")}
          >
            继续纪要
          </Button>
        )}
        {(!host || status.state === "RECORDING") && (
          <Button
            type={status.myConsent ? "default" : "primary"}
            icon={<AudioOutlined />}
            loading={busy}
            onClick={() => void consent(!status.myConsent)}
          >
            {status.myConsent ? "停止记录本人语音" : "允许记录本人语音"}
          </Button>
        )}
        <Button type="link" onClick={onOpen}>
          查看会议纪要
        </Button>
      </Space>
    </div>
  );
}

/** 通过统一详情接口展示实时逐字稿、录制区间和会后 AI 总结，允许下载可编辑的 Markdown。 */
export function MeetingMinutesDialog({ callId, onClose }: { callId: number; onClose: () => void }) {
  const [detail, setDetail] = useState<MeetingDetail>();
  const [error, setError] = useState("");
  const [busy, setBusy] = useState(false);

  useEffect(() => {
    let alive = true;
    let timer: number | undefined;
    let inFlight = false;
    let interval = 1200;
    async function refresh() {
      if (inFlight) return;
      inFlight = true;
      try {
        const result = await api<MeetingDetail>(`/im/calls/${callId}/minutes`);
        if (alive) {
          setDetail(result);
          setError("");
          // 只在纪要详情打开且尚有转写任务时加快刷新，完成后降低查询频率。
          interval = result.state === "READY" || result.state === "FAILED" ? 3500 : 1200;
        }
      } catch (e) {
        if (alive) setError((e as Error).message);
      } finally {
        inFlight = false;
        if (alive) {
          window.clearTimeout(timer);
          timer = window.setTimeout(() => void refresh(), interval);
        }
      }
    }
    void refresh();
    const listener = () => void refresh();
    window.addEventListener(IM_CHANGED, listener);
    return () => {
      alive = false;
      window.clearTimeout(timer);
      window.removeEventListener(IM_CHANGED, listener);
    };
  }, [callId]);

  const exportText = () => {
    if (!detail) return "";
    const timeline = detail.transcript
      .map((line) => `- [${stamp(line.startMs - detail.startedMs)}] ${line.speaker}：${line.text}`)
      .join("\n");
    const ranges = detail.segments
      .map(
        (segment, index) =>
          `- 第 ${index + 1} 段 ${stamp(segment.startedMs - detail.startedMs)} — ${segment.endedMs === null ? "记录中" : stamp(segment.endedMs - detail.startedMs)}`,
      )
      .join("\n");
    return `# 会议纪要\n\n${detail.summary || "AI 总结尚未完成"}\n\n## 录制区间\n${ranges}\n\n## 发言时间线\n${timeline}`;
  };

  function download() {
    const url = URL.createObjectURL(
      new Blob([exportText()], { type: "text/markdown;charset=utf-8" }),
    );
    const anchor = document.createElement("a");
    anchor.href = url;
    anchor.download = `会议纪要-${callId}.md`;
    anchor.click();
    window.setTimeout(() => URL.revokeObjectURL(url), 500);
  }

  async function retry() {
    setBusy(true);
    try {
      await api(`/im/calls/${callId}/minutes/retry`, { method: "POST" });
      imChanged();
      message.success("已重新提交会议纪要");
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      setBusy(false);
    }
  }

  const failures = detail?.progress.FAILED || 0;
  return (
    <Modal
      open
      zIndex={1350}
      title="AI 会议纪要"
      onCancel={onClose}
      width={780}
      footer={
        detail && (
          <Space>
            <Button
              onClick={() =>
                void navigator.clipboard
                  .writeText(exportText())
                  .then(() => message.success("已复制纪要"))
                  .catch(() => message.error("复制失败"))
              }
            >
              复制纪要
            </Button>
            <Button icon={<DownloadOutlined />} type="primary" onClick={download}>
              下载 Markdown
            </Button>
          </Space>
        )
      }
    >
      {error ? (
        <Alert type="error" showIcon message={error} />
      ) : !detail ? (
        <Spin />
      ) : (
        <div className="imMeetingDetail">
          <Space wrap>
            <Tag
              color={
                detail.state === "READY" ? "green" : detail.state === "FAILED" ? "red" : "blue"
              }
            >
              {stateText[detail.state]}
            </Tag>
            <Text type="secondary">
              {detail.participants.length} 位参会成员 · {detail.segments.length} 段录制区间
            </Text>
            {detail.canRetry &&
              (detail.state === "FAILED" || (detail.state === "READY" && failures > 0)) && (
                <Button size="small" loading={busy} onClick={() => void retry()}>
                  重试纪要
                </Button>
              )}
          </Space>
          {detail.error && <Alert type="error" message={detail.error} showIcon />}
          {failures > 0 && (
            <Alert
              type="warning"
              showIcon
              message={`${failures} 个音频片段转写失败，当前记录可能不完整。`}
            />
          )}
          <section>
            <Title level={5}>AI 会议总结</Title>
            {detail.summary ? (
              <div className="aiAnswerMarkdown">
                <ReactMarkdown remarkPlugins={[remarkGfm]}>{detail.summary}</ReactMarkdown>
              </div>
            ) : (
              <Text type="secondary">
                {detail.state === "FAILED"
                  ? "生成失败，可由发起者重试。"
                  : "通话结束并完成转写后自动生成。"}
              </Text>
            )}
          </section>
          <section>
            <Title level={5}>录制区间</Title>
            {detail.segments.map((segment, index) => (
              <div className="imMeetingSegment" key={segment.id}>
                <Text strong>第 {index + 1} 段</Text>
                <Text>
                  {stamp(segment.startedMs - detail.startedMs)} –{" "}
                  {segment.endedMs === null ? "记录中" : stamp(segment.endedMs - detail.startedMs)}
                </Text>
              </div>
            ))}
          </section>
          <section>
            <Title level={5}>发言时间线</Title>
            {detail.transcript.length ? (
              detail.transcript.map((line, index) => (
                <article className="imMeetingLine" key={`${line.userId}-${line.startMs}-${index}`}>
                  <div>
                    <Text strong>{line.speaker}</Text>
                    <Text type="secondary">{stamp(line.startMs - detail.startedMs)}</Text>
                  </div>
                  <p>{line.text}</p>
                </article>
              ))
            ) : (
              <Text type="secondary">暂无已识别发言，音频片段转写完成后将显示在这里。</Text>
            )}
          </section>
        </div>
      )}
    </Modal>
  );
}
