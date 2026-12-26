import { Button, Checkbox, Modal, Space, message } from "antd";
import { useEffect, useRef, useState } from "react";
import { api } from "../api";
import { imChanged } from "./types";

type Mode = "录音" | "录像";
type Source = { audio?: MediaStream; camera?: MediaStream; screen?: MediaStream };
type Notice = { id: string; mode: Mode; action: "ask" | "yes" | "stop" | "live" };
type Session = {
  id: string;
  mode: Mode;
  owner?: string;
  call: number;
  conversation: number;
  members: string[];
  agreed: Set<string>;
  started?: number;
  deadline?: number;
  capture?: ReturnType<typeof capture>;
};

// 仅合成通话轨道，不捕获页面、通知或聊天内容。
function capture(
  mode: Mode,
  sources: () => Source[],
  done: (blob: Blob) => void,
  fail: () => void,
) {
  const video = mode === "录像";
  const formats = video ? ["video/webm;codecs=vp8,opus", "video/mp4"] : ["audio/webm", "audio/mp4"];
  const mimeType = formats.find((f) => MediaRecorder.isTypeSupported(f));
  if (!mimeType) throw Error("当前浏览器不支持该录制格式");
  const context = new AudioContext();
  const mix = context.createMediaStreamDestination();
  const inputs = new Map<MediaStream, MediaStreamAudioSourceNode>();
  const tiles = new Map<MediaStream, HTMLVideoElement>();
  const canvas = document.createElement("canvas");
  canvas.width = 1280;
  canvas.height = 720;
  const ctx = canvas.getContext("2d")!;
  const stream = new MediaStream(mix.stream.getAudioTracks());
  let timer: number | undefined;
  function release() {
    clearInterval(timer);
    tiles.forEach((el) => {
      el.srcObject = null;
    });
    stream.getTracks().forEach((track) => track.stop());
    void context.close();
  }
  function update() {
    const list = sources();
    const audio = new Set(list.flatMap((s) => (s.audio ? [s.audio] : [])));
    inputs.forEach((node, key) => {
      if (!audio.has(key)) {
        node.disconnect();
        inputs.delete(key);
      }
    });
    for (const key of audio) {
      if (inputs.has(key) || !key.active) continue;
      const node = context.createMediaStreamSource(key);
      node.connect(mix);
      inputs.set(key, node);
    }
    if (!video) return;
    const screen = list.find((s) => s.screen)?.screen;
    const cameras = list.flatMap((s) => (s.camera ? [s.camera] : []));
    const tracks = screen ? [screen, ...cameras] : cameras;
    tiles.forEach((el, key) => {
      if (!tracks.includes(key)) {
        el.srcObject = null;
        tiles.delete(key);
      }
    });
    ctx.fillStyle = "#182536";
    ctx.fillRect(0, 0, 1280, 720);
    const cols = Math.max(1, Math.ceil(Math.sqrt(cameras.length)));
    tracks.forEach((key, index) => {
      let el = tiles.get(key);
      if (!el) {
        el = document.createElement("video");
        el.muted = true;
        el.playsInline = true;
        el.srcObject = key;
        void el.play().catch(() => {});
        tiles.set(key, el);
      }
      if (!el.videoWidth || el.readyState < 2) return;
      const main = key === screen;
      const w = screen ? (main ? (cameras.length ? 1000 : 1280) : 280) : 1280 / cols;
      const h = screen
        ? main
          ? 720
          : 720 / cameras.length
        : 720 / Math.ceil(cameras.length / cols);
      const x = screen ? (main ? 0 : 1000) : (index % cols) * w;
      const y = screen ? (main ? 0 : (index - 1) * h) : Math.floor(index / cols) * h;
      const k = Math.min(w / el.videoWidth, h / el.videoHeight);
      const dw = k * el.videoWidth,
        dh = k * el.videoHeight;
      ctx.drawImage(el, x + (w - dw) / 2, y + (h - dh) / 2, dw, dh);
    });
  }
  try {
    if (video) stream.addTrack(canvas.captureStream(20).getVideoTracks()[0]);
    const recorder = new MediaRecorder(stream, { mimeType, videoBitsPerSecond: 1200000 });
    const chunks: Blob[] = [];
    let size = 0;
    recorder.ondataavailable = ({ data }) => {
      chunks.push(data);
      size += data.size;
      if (size >= 500 * 1024 * 1024) fail();
    };
    recorder.onerror = fail;
    recorder.onstop = () => {
      release();
      done(new Blob(chunks, { type: mimeType }));
    };
    update();
    timer = window.setInterval(update, video ? 50 : 200);
    recorder.start(1000);
    return {
      stop() {
        if (recorder.state !== "inactive") recorder.stop();
      },
      pause() {
        if (recorder.state === "recording") recorder.pause();
      },
      resume() {
        update();
        if (recorder.state === "paused") recorder.resume();
      },
    };
  } catch (e) {
    release();
    throw e;
  }
}

export function useRecording(
  call: number | undefined,
  conversation: number | undefined,
  members: string[],
  sources: () => Source[],
  send: (key: string, data: Notice) => Promise<void>,
) {
  const session = useRef<Session>();
  const latest = useRef({ sources, send, members, call });
  latest.current = { sources, send, members, call };
  const [label, setLabel] = useState("");
  const [choosing, choose] = useState(false);
  const [file, setFile] = useState<File>();
  const [target, setTarget] = useState(0);
  const [share, setShare] = useState(false);
  const [busy, setBusy] = useState(false);
  const [saved, setSaved] = useState(false);
  const [progress, setProgress] = useState(0);
  function notify(s: Session, action: Notice["action"], keys = s.members) {
    for (const key of keys) {
      void latest.current.send(key, { action, id: s.id, mode: s.mode }).catch(() => {
        if (session.current === s) {
          message.error("录制通知失败，已停止");
          stop();
        }
      });
    }
  }
  function stop(broadcast = true) {
    const s = session.current;
    session.current = undefined;
    setLabel("");
    if (!s) return;
    if (broadcast && latest.current.call === s.call)
      notify(s, "stop", s.owner ? [s.owner] : s.members);
    s.capture?.stop();
  }
  function start(mode: Mode) {
    choose(false);
    if (!call || !conversation || !members.length || session.current || file) return;
    if (!window.MediaRecorder || !window.AudioContext) return message.error("浏览器不支持录制");
    const s: Session = {
      call,
      conversation,
      mode,
      members,
      id: crypto.randomUUID(),
      agreed: new Set(),
    };
    session.current = s;
    s.deadline = Date.now() + 60000;
    setLabel("等待全员同意");
    notify(s, "ask");
  }
  function receive(key: string, data: Notice) {
    const s = session.current;
    const state = latest.current;
    if (!state.call || !state.members.includes(key)) return;
    if (data.action === "ask" && ["录音", "录像"].includes(data.mode)) {
      if (s || file) {
        void state.send(key, { ...data, action: "stop" }).catch(() => {});
        return;
      }
      session.current = {
        id: data.id,
        mode: data.mode,
        call: state.call,
        conversation: 0,
        deadline: Date.now() + 65000,
        members: [],
        owner: key,
        agreed: new Set(),
      };
      setLabel("请求" + data.mode);
      return;
    }
    if (!s || data.id !== s.id) return;
    if (data.action === "stop" && (!s.owner || s.owner === key)) {
      stop(!s.owner);
      message.info("对方已拒绝或停止录制");
    } else if (data.action === "live" && s.owner === key && s.agreed.has(key)) {
      s.started = Date.now();
      setLabel("🔴 " + s.mode + "中");
    } else if (data.action === "yes" && !s.owner && !s.started) {
      s.agreed.add(key);
      if (!state.members.every((k) => s.agreed.has(k))) return;
      try {
        if (s.capture) s.capture.resume();
        else
          s.capture = capture(
            s.mode,
            () => latest.current.sources(),
            (blob) => {
              if (!blob.size) return message.error("没有可保存的录制内容");
              const ext = blob.type.includes("webm") ? "webm" : s.mode === "录像" ? "mp4" : "m4a";
              setTarget(s.conversation);
              setShare(false);
              setSaved(false);
              setFile(new File([blob], s.mode + "-" + Date.now() + "." + ext, { type: blob.type }));
            },
            () => {
              message.warning("录制中断或已达到容量上限");
              stop();
            },
          );
        s.started = Date.now();
        setLabel("🔴 " + s.mode + "中");
        notify(s, "live");
      } catch {
        message.error("无法启动录制，请检查浏览器支持");
        stop();
      }
    }
  }
  function sync(id?: number, keys: string[] = []) {
    const s = session.current;
    if (!s) return;
    if (s.call !== id || !keys.length || (s.owner && !keys.includes(s.owner))) return stop(false);
    if (!s.started && s.deadline && Date.now() > s.deadline) {
      message.info("录制确认已超时");
      return stop();
    }
    if (s.owner) return;
    const added = keys.filter((k) => !s.members.includes(k));
    s.members = keys;
    if (added.length) {
      s.capture?.pause();
      s.started = undefined;
      s.deadline = Date.now() + 60000;
      added.forEach((k) => s.agreed.delete(k));
      setLabel("等待新成员同意");
      notify(s, "ask", added);
    }
  }
  useEffect(() => {
    const warn = (event: BeforeUnloadEvent) => {
      if (!session.current?.capture && !file) return;
      event.preventDefault();
      event.returnValue = true;
    };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [file]);
  useEffect(
    () => () => {
      session.current?.capture?.stop();
    },
    [],
  );
  async function save() {
    if (!file || busy) return;
    if (!saved) {
      const url = URL.createObjectURL(file);
      const a = document.createElement("a");
      a.href = url;
      a.download = file.name;
      a.click();
      window.setTimeout(() => URL.revokeObjectURL(url), 60000);
      setSaved(true);
    }
    if (share) {
      setBusy(true);
      setProgress(0);
      try {
        const id = crypto.randomUUID();
        const size = 2 * 1024 * 1024;
        for (let offset = 0; offset < file.size; offset += size) {
          const form = new FormData();
          form.append("file", file.slice(offset, offset + size), file.name);
          const suffix = offset + size >= file.size ? "?format=" + file.name.split(".").pop() : "";
          await api(`/im/conversations/${target}/recordings/${id}/${offset / size}${suffix}`, {
            method: "POST",
            body: form,
          });
          setProgress(Math.min(100, Math.round(((offset + size) / file.size) * 100)));
        }
        imChanged();
        message.success("已分享到通话所在会话");
      } catch {
        message.error("分享失败，可重试或保留本地文件");
        return;
      } finally {
        setBusy(false);
      }
    }
    setFile(undefined);
  }
  const s = session.current;
  const seconds = s?.started ? Math.floor((Date.now() - s.started) / 1000) : 0;
  const status =
    label +
    (s?.started
      ? " " + Math.floor(seconds / 60) + ":" + String(seconds % 60).padStart(2, "0")
      : "");
  return {
    sync,
    receive,
    status,
    ready: !!call,
    controls: s ? (
      <Button danger onClick={() => stop()}>
        {status} · 停止
      </Button>
    ) : (
      <Button disabled={!members.length || !!file} onClick={() => choose(true)}>
        录制
      </Button>
    ),
    dialogs: (
      <>
        <Modal
          zIndex={1500}
          title="录制通话"
          open={choosing && !!call && !s}
          footer={null}
          onCancel={() => choose(false)}
        >
          <p>全员同意后开始，默认保存到本机。录制期间请保持页面打开，单次上限约 500 MB。</p>
          <Space>
            <Button onClick={() => start("录音")}>仅录音</Button>
            <Button onClick={() => start("录像")}>录制画面和声音</Button>
          </Space>
        </Modal>
        <Modal
          zIndex={1500}
          title={"对方请求" + s?.mode}
          open={!!s?.owner && !s.agreed.has(s.owner)}
          okText="同意"
          cancelText="拒绝"
          onCancel={() => stop()}
          onOk={() => {
            if (!s?.owner) return;
            s.agreed.add(s.owner);
            notify(s, "yes", [s.owner]);
            setLabel("已同意，等待录制");
          }}
        >
          对方将保存通话声音{s?.mode === "录像" && "、摄像头画面及共享屏幕"}
          ，并可分享到本次会话。你可以随时停止录制。
        </Modal>
        <Modal
          zIndex={1500}
          title="保存通话录制"
          open={!!file}
          maskClosable={false}
          confirmLoading={busy}
          okText={
            busy
              ? "分享中 " + progress + "%"
              : saved
                ? share
                  ? "重试分享"
                  : "完成"
                : share
                  ? "保存并分享"
                  : "保存到本机"
          }
          cancelText={saved ? "关闭" : "放弃文件"}
          onCancel={() => {
            if (!busy) setFile(undefined);
          }}
          onOk={save}
        >
          <p>
            {file?.name} · {((file?.size || 0) / 1048576).toFixed(1)} MB
          </p>
          <Checkbox disabled={busy} checked={share} onChange={(e) => setShare(e.target.checked)}>
            分享到当前通话所在会话（会话成员可下载）
          </Checkbox>
        </Modal>
      </>
    ),
  };
}
