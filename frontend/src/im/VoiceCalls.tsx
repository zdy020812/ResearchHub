import { useRecording } from "./CallRecording";
import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import { Avatar, Button, Tag, Typography, message } from "antd";
import {
  AudioMutedOutlined,
  AudioOutlined,
  PhoneOutlined,
  TeamOutlined,
  MinusOutlined,
  UserAddOutlined,
  VideoCameraOutlined,
  VideoCameraAddOutlined,
  DesktopOutlined,
} from "@ant-design/icons";
import { api } from "../api";
import { IM_CHANGED, imChanged, type CallMode, type Member } from "./types";
import CallWindow from "./CallWindow";
import {
  MeetingControls,
  MeetingMinutesDialog,
  useMeetingRecorder,
  type MinutesStatus,
} from "./MeetingMinutes";
import GroupCallPicker from "./GroupCallPicker";
import CallMediaStage, {
  type MediaParticipant,
  type VideoKind,
  type VideoStreams,
} from "./CallMediaStage";

const { Title, Text } = Typography;
type Participant = MediaParticipant;
type Call = {
  id: number;
  conversationId: number;
  group: boolean;
  mode: CallMode;
  name: string;
  avatar: string | null;
  initiator: Member;
  inviter?: Member;
  status: "OPEN" | "ENDED";
  ringUntil: string;
  myRingUntil?: string;
  connectedAt: string | null;
  myState: "INVITED" | "JOINED" | "DECLINED" | "LEFT" | "AVAILABLE";
  myClient: string | null;
  participants: Participant[];
  minutes?: MinutesStatus | null;
  invitees?: (Member & { state: "INVITED" | "DECLINED" | "LEFT"; ringUntil?: string })[];
};
type Signal = {
  id: number;
  call_id: number;
  from_user: number;
  from_client: string;
  kind: "OFFER" | "ANSWER" | "ICE" | "RECORD";
  payload: string;
};
type Sync = { calls: Call[]; signals: Signal[] };
type Peer = {
  pc: RTCPeerConnection;
  remote: Participant;
  pending: RTCIceCandidateInit[];
  queue: Promise<void>;
  retries: number;
};
type RemoteAudio = { stream: MediaStream; name: string };
type VoiceContextValue = {
  calls: Call[];
  currentId?: number;
  busy: boolean;
  start: (conversationId: number, memberIds?: number[], mode?: CallMode) => void;
  show: () => void;
};
const VoiceContext = createContext<VoiceContextValue>({
  calls: [],
  busy: false,
  start: () => {},
  show: () => {},
});

export function useVoiceCalls() {
  return useContext(VoiceContext);
}

/** 后端时间使用 UTC；本地时钟只用于显示响铃窗口和通话时长。 */
function epoch(value: string) {
  return new Date(
    value.endsWith("Z") || /[+-]\d\d:\d\d$/.test(value) ? value : value.replace(" ", "T") + "Z",
  ).getTime();
}
function duration(start: string | null, now: number) {
  const seconds = start ? Math.max(0, Math.floor((now - epoch(start)) / 1000)) : 0;
  return [Math.floor(seconds / 60), seconds % 60].map((n) => String(n).padStart(2, "0")).join(":");
}
const peerKey = (person: Participant) => `${person.id}:${person.clientId}`;

/** 音频标签不依赖通话窗口是否最小化，始终播放实际收到的远端媒体轨道。 */
function AudioStream({ remote }: { remote: RemoteAudio }) {
  const audio = useRef<HTMLAudioElement>(null);
  const [blocked, setBlocked] = useState(false);
  useEffect(() => {
    const element = audio.current;
    if (!element) return;
    element.srcObject = remote.stream;
    void element
      .play()
      .then(() => setBlocked(false))
      .catch(() => setBlocked(true));
    return () => {
      element.srcObject = null;
    };
  }, [remote.stream]);
  return (
    <>
      <audio ref={audio} autoPlay playsInline />
      {blocked && (
        <Button
          size="small"
          type="link"
          onClick={() =>
            void audio.current
              ?.play()
              .then(() => setBlocked(false))
              .catch(() => {})
          }
        >
          播放 {remote.name} 的语音
        </Button>
      )}
    </>
  );
}

/**
 * 在登录后的应用布局中持有麦克风、摄像头、共享屏幕、PeerConnection 和来电窗口，页面导航不会中断通话。
 * 每个群成员之间形成一条 WebRTC 音视频连接；所有信令仍走鉴权的消息服务。
 */
export function VoiceCallProvider({ userId, children }: { userId: number; children: ReactNode }) {
  const device = useRef(crypto.randomUUID());
  const [calls, setCalls] = useState<Call[]>([]);
  const [currentId, setCurrentId] = useState<number>();
  const [busy, setBusy] = useState(false);
  const [muted, setMuted] = useState(false);
  const [minimized, setMinimized] = useState(false);
  const [minutesDetail, setMinutesDetail] = useState<number>();
  const [inviteOpen, setInviteOpen] = useState(false);
  const [inviteBusy, setInviteBusy] = useState(false);
  const [now, setNow] = useState(Date.now());
  const [peerStates, setPeerStates] = useState<Record<string, RTCPeerConnectionState>>({});
  const [remoteAudio, setRemoteAudio] = useState<Record<string, RemoteAudio>>({});
  // 视频流和音频流分别持有，停止共享时不会影响麦克风或摄像头。
  const [localVideo, setLocalVideo] = useState<VideoStreams>({});
  const [remoteVideo, setRemoteVideo] = useState<Record<string, VideoStreams>>({});
  const [mediaBusy, setMediaBusy] = useState<VideoKind>();
  const videos = useRef<VideoStreams>({});
  const mediaBusyRef = useRef(false);
  const mediaPublishQueue = useRef(Promise.resolve());
  const current = useRef<number>();
  const media = useRef<MediaStream>();
  const iceServers = useRef<RTCIceServer[]>([]);
  const peers = useRef(new Map<string, Peer>());
  const cursor = useRef(0);
  const generation = useRef(0);
  const busyRef = useRef(false);
  const alive = useRef(true);
  const syncNow = useRef<() => void>(() => {});
  const muteRef = useRef(false);
  const lastHeartbeat = useRef(0);
  const lastSync = useRef(0);

  const active = calls.find(
    (call) =>
      call.id === currentId &&
      call.myState === "JOINED" &&
      call.myClient === device.current &&
      call.status === "OPEN",
  );
  const meetingCapture = useMeetingRecorder(
    active?.id,
    active?.minutes,
    media.current,
    device.current,
    muted,
  );

  const recording = useRecording(active?.id, active?.conversationId,
    active?.participants.filter(p => p.id !== userId).map(peerKey) || [],
    () => (active?.participants || []).map(p => {
      const key = peerKey(p);
      const local = p.id === userId;
      const streams = local ? localVideo : remoteVideo[key];
      return {
        audio: local ? media.current : remoteAudio[key]?.stream,
        camera: local || p.cameraEnabled ? streams?.camera : undefined,
        screen: local || p.screenSharing ? streams?.screen : undefined,
      };
    }),
    (key, data) => {
      const peer = peers.current.get(key);
      if (!peer) return Promise.reject();
      return signal(peer, "RECORD", data);
    });
  const recordingRef = useRef(recording);
  recordingRef.current = recording;

  const incoming =
    !currentId &&
    !busy &&
    calls.find(
      (call) =>
        call.status === "OPEN" &&
        call.myState === "INVITED" &&
        call.initiator.id !== userId &&
        epoch(call.myRingUntil || call.ringUntil) > now,
    );

  /** 释放本地媒体和远端连接，确保挂断、退出登录及卸载页面都会关闭麦克风、摄像头和共享屏幕。 */
  function clearMedia(updateUi = true) {
    recordingRef.current.sync();
    generation.current++;
    current.current = undefined;
    for (const peer of peers.current.values()) peer.pc.close();
    peers.current.clear();
    media.current?.getTracks().forEach((track) => track.stop());
    media.current = undefined;
    Object.values(videos.current).forEach((stream) =>
      stream?.getTracks().forEach((track) => track.stop()),
    );
    videos.current = {};
    mediaBusyRef.current = false;
    mediaPublishQueue.current = Promise.resolve();
    muteRef.current = false;
    if (updateUi && alive.current) {
      setCurrentId(undefined);
      setMuted(false);
      setMinimized(false);
      setInviteOpen(false);
      setInviteBusy(false);
      setPeerStates({});
      setRemoteAudio({});
      setLocalVideo({});
      setRemoteVideo({});
      setMediaBusy(undefined);
    }
  }

  /** 浏览器权限申请源于用户主动点击。只有用户实际获得麦克风后才发起来电或接听。 */
  async function prepare(wantCamera: boolean) {
    if (!navigator.mediaDevices?.getUserMedia || typeof RTCPeerConnection === "undefined") {
      throw new Error("当前浏览器无法使用麦克风，请通过 HTTPS 或本机 localhost 打开平台");
    }
    try {
      iceServers.current = await api<RTCIceServer[]>("/im/calls/config");
      const captured = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
        video: wantCamera
          ? { width: { ideal: 1280 }, height: { ideal: 720 }, frameRate: { ideal: 20, max: 30 } }
          : false,
      });
      if (!alive.current) {
        captured.getTracks().forEach((track) => track.stop());
        throw new Error("通话页面已关闭");
      }
      media.current = new MediaStream(captured.getAudioTracks());
      if (captured.getVideoTracks().length) {
        const stream = new MediaStream(captured.getVideoTracks());
        videos.current = { camera: stream };
        setLocalVideo(videos.current);
        watchVideoEnd("camera", stream);
      }
    } catch (e) {
      if (e instanceof DOMException) {
        throw new Error(
          e.name === "NotAllowedError"
            ? `请允许浏览器使用${wantCamera ? "麦克风和摄像头" : "麦克风"}后再试`
            : `无法使用${wantCamera ? "麦克风或摄像头" : "麦克风"}，请检查设备和权限`,
        );
      }
      throw e;
    }
  }

  /** 每条连接按顺序处理 SDP 与 ICE，避免候选地址早于对端描述而造成协商异常。 */
  function enqueue(peer: Peer, action: () => Promise<void>) {
    peer.queue = peer.queue
      .then(async () => {
        if (peer.pc.signalingState !== "closed") await action();
      })
      .catch(() => {
        if (current.current !== undefined && peer.pc.signalingState !== "closed") {
          setPeerStates((old) => ({ ...old, [peerKey(peer.remote)]: peer.pc.connectionState }));
        }
      });
    return peer.queue;
  }

  function signal(peer: Peer, kind: Signal["kind"], value: unknown) {
    const id = current.current;
    if (id === undefined || peers.current.get(peerKey(peer.remote)) !== peer)
      return Promise.resolve();
    return api(`/im/calls/${id}/signal`, {
      method: "POST",
      body: JSON.stringify({
        clientId: device.current,
        toUser: peer.remote.id,
        toClient: peer.remote.clientId,
        kind,
        payload: JSON.stringify(value),
      }),
    }).then(() => {});
  }

  /**
   * 由发起 SDP 的一端预留麦克风、摄像头和屏幕三条媒体通道。
   * 回答端使用 offer 中对应的通道，双方通过固定的媒体顺序区分两路视频。
   * 后续打开或关闭设备只替换轨道，不需要挂断或重新发起通话。
   */
  async function bindLocalTracks(peer: Peer) {
    const transceivers = peer.pc.getTransceivers();
    const audio = transceivers.find((slot) => slot.receiver.track.kind === "audio");
    const video = transceivers.filter((slot) => slot.receiver.track.kind === "video");
    const slots = [
      { slot: audio, track: media.current?.getAudioTracks()[0] },
      { slot: video[0], track: videos.current.camera?.getVideoTracks()[0] },
      { slot: video[1], track: videos.current.screen?.getVideoTracks()[0] },
    ];
    await Promise.all(
      slots.map(async ({ slot, track }) => {
        if (!slot) return;
        slot.direction = "sendrecv";
        await slot.sender.replaceTrack(track || null);
      }),
    );
  }

  function offer(peer: Peer, restart = false) {
    return enqueue(peer, async () => {
      if (peer.pc.signalingState !== "stable") return;
      await bindLocalTracks(peer);
      const description = await peer.pc.createOffer({ iceRestart: restart });
      await peer.pc.setLocalDescription(description);
      await signal(peer, "OFFER", peer.pc.localDescription);
    });
  }

  function createPeer(remote: Participant) {
    const key = peerKey(remote);
    const pc = new RTCPeerConnection({ iceServers: iceServers.current });
    const peer: Peer = { pc, remote, pending: [], queue: Promise.resolve(), retries: 0 };
    peers.current.set(key, peer);
    if (userId < remote.id) {
      pc.addTransceiver("audio", { direction: "sendrecv" });
      pc.addTransceiver("video", { direction: "sendrecv" }); // 摄像头
      pc.addTransceiver("video", { direction: "sendrecv" }); // 共享屏幕
    }
    pc.ontrack = ({ track, transceiver }) => {
      if (peers.current.get(key) !== peer) return;
      const stream = new MediaStream([track]);
      if (track.kind === "audio") {
        setRemoteAudio((old) => ({ ...old, [key]: { stream, name: remote.name } }));
      } else {
        const slots = pc.getTransceivers().filter((slot) => slot.receiver.track.kind === "video");
        const kind: VideoKind = slots.indexOf(transceiver) === 1 ? "screen" : "camera";
        setRemoteVideo((old) => ({ ...old, [key]: { ...old[key], [kind]: stream } }));
      }
    };
    pc.onicecandidate = ({ candidate }) => {
      if (candidate) void signal(peer, "ICE", candidate.toJSON()).catch(() => {});
    };
    pc.onconnectionstatechange = () => {
      if (peers.current.get(key) !== peer) return;
      setPeerStates((old) => ({ ...old, [key]: pc.connectionState }));
      // 只有编号较小的成员主动协商，避免双向同时发 offer。连接失败时有限次重建 ICE。
      if (pc.connectionState === "failed" && userId < remote.id && peer.retries < 2) {
        peer.retries++;
        void offer(peer, true);
      }
    };
    setPeerStates((old) => ({ ...old, [key]: "new" }));
    if (userId < remote.id) void offer(peer);
    return peer;
  }

  /** 根据服务端最新参与列表添加或关闭连接。退群、被踢或挂断后立即移除对应远端音频。 */
  function reconcile(call: Call) {
    const remote = call.participants.filter((person) => person.id !== userId);
    const keys = new Set(remote.map(peerKey));
    for (const [key, peer] of peers.current) {
      if (!keys.has(key)) {
        peers.current.delete(key);
        peer.pc.close();
        setRemoteAudio((old) => {
          const next = { ...old };
          delete next[key];
          return next;
        });
        setRemoteVideo((old) => {
          const next = { ...old };
          delete next[key];
          return next;
        });
        setPeerStates((old) => {
          const next = { ...old };
          delete next[key];
          return next;
        });
      }
    }
    for (const person of remote) if (!peers.current.has(peerKey(person))) createPeer(person);
  }

  async function processSignal(event: Signal) {
    const peer = peers.current.get(`${event.from_user}:${event.from_client}`);
    if (event.call_id !== current.current) return true;
    // 参与者可能在快照返回后才加入并发出 offer；保留此信令游标，下一轮补齐参与者后再处理。
    if (event.kind === "RECORD") {
      if (!recordingRef.current.ready) return false;
      recordingRef.current.receive(`${event.from_user}:${event.from_client}`, JSON.parse(event.payload));
      return true;
    }
    if (!peer) return false;
    await enqueue(peer, async () => {
      const payload = JSON.parse(event.payload);
      if (event.kind === "ICE") {
        if (!peer.pc.remoteDescription) peer.pending.push(payload);
        else await peer.pc.addIceCandidate(payload);
        return;
      }
      if (event.kind === "ANSWER" && peer.pc.signalingState !== "have-local-offer") return;
      await peer.pc.setRemoteDescription(payload);
      for (const candidate of peer.pending.splice(0)) await peer.pc.addIceCandidate(candidate);
      if (event.kind === "OFFER") {
        await bindLocalTracks(peer);
        const answer = await peer.pc.createAnswer();
        await peer.pc.setLocalDescription(answer);
        await signal(peer, "ANSWER", peer.pc.localDescription);
      }
    });
    return true;
  }

  // 全局 WebSocket 通知和定时补拉共用一个同步循环，信令使用单调游标，重复通知不会重复处理。
  useEffect(() => {
    alive.current = true;
    let stopped = false;
    let inFlight = false;
    let again = false;
    let poll: number | undefined;
    async function sync() {
      if (stopped) return;
      if (inFlight) {
        again = true;
        return;
      }
      inFlight = true;
      const version = generation.current;
      try {
        const snapshot = await api<Sync>(
          `/im/calls/sync?clientId=${device.current}&after=${cursor.current}`,
        );
        if (stopped || version !== generation.current) return;
        lastSync.current = Date.now();
        setCalls(snapshot.calls);
        if (current.current !== undefined) {
          const call = snapshot.calls.find(
            (c) =>
              c.id === current.current &&
              c.myClient === device.current &&
              c.myState === "JOINED" &&
              c.status === "OPEN",
          );
          if (!call) {
            clearMedia();
            message.info("通话已结束");
          } else {
            recordingRef.current.sync(call.id, call.participants.filter(p => p.id !== userId).map(peerKey));
            reconcile(call);
            // 状态请求偶尔遇到网络失败时，对照服务端快照补同步当前设备的实际状态。
            const self = call.participants.find((person) => person.id === userId);
            if (
              self &&
              (self.cameraEnabled !== Boolean(videos.current.camera) ||
                self.screenSharing !== Boolean(videos.current.screen))
            ) {
              void publishMedia(call.id);
            }
            if (Date.now() - lastHeartbeat.current >= 8000) {
              lastHeartbeat.current = Date.now();
              void api(`/im/calls/${call.id}/heartbeat`, {
                method: "POST",
                body: JSON.stringify({ clientId: device.current }),
              }).catch(() => {});
            }
          }
        }
        for (const event of snapshot.signals) {
          if (stopped || version !== generation.current) break;
          if (!(await processSignal(event))) {
            // 本次信令所属的对端尚未出现在参与列表，保持原游标，等待下一次同步。
            break;
          }
          if (stopped || version !== generation.current) break;
          cursor.current = Math.max(cursor.current, event.id);
        }
        if (snapshot.signals.length === 100) again = true;
      } catch {
        // 短暂断网时保留媒体；长时间无法与服务端续期则同步释放本地麦克风。
        if (current.current !== undefined && Date.now() - lastSync.current > 30000) {
          clearMedia();
          message.warning("通话连接已超时");
        }
      } finally {
        inFlight = false;
        if (!stopped) {
          window.clearTimeout(poll);
          poll = window.setTimeout(() => void sync(), current.current === undefined ? 5000 : 1500);
          if (again) {
            again = false;
            void sync();
          }
        }
      }
    }
    const trigger = () => void sync();
    syncNow.current = trigger;
    window.addEventListener(IM_CHANGED, trigger);
    window.addEventListener("online", trigger);
    // pagehide 使用 keepalive 尽力通知服务端，异常退出由心跳租约处理。
    const pagehide = () => {
      const id = current.current;
      if (id === undefined) return;
      const csrf =
        document.cookie
          .split("; ")
          .find((v) => v.startsWith("rh_csrf="))
          ?.split("=")[1] || "";
      void fetch(`/api/im/calls/${id}/leave`, {
        method: "POST",
        headers: { "Content-Type": "application/json", "X-CSRF-Token": csrf },
        body: JSON.stringify({ clientId: device.current }),
        keepalive: true,
      }).catch(() => {});
      clearMedia(false);
    };
    window.addEventListener("pagehide", pagehide);
    const clock = window.setInterval(() => setNow(Date.now()), 1000);
    void sync();
    return () => {
      stopped = true;
      alive.current = false;
      window.clearTimeout(poll);
      window.clearInterval(clock);
      window.removeEventListener(IM_CHANGED, trigger);
      window.removeEventListener("online", trigger);
      window.removeEventListener("pagehide", pagehide);
      syncNow.current = () => {};
      clearMedia(false);
    };
  }, [device, userId]);

  /** 先建立麦克风，再调用发起/接听接口；失败时释放媒体，防止麦克风遗留开启。 */
  async function connect(path: string, body: object, wantCamera = false) {
    if (busyRef.current) return;
    if (current.current !== undefined) {
      setMinimized(false);
      message.info("您正在进行通话");
      return;
    }
    busyRef.current = true;
    setBusy(true);
    generation.current++;
    try {
      await prepare(wantCamera);
      // 每次接听使用新的浏览器连接标识；快速离开再加入时，其他成员也会重建对应 PeerConnection。
      generation.current++;
      device.current = crypto.randomUUID();
      cursor.current = 0;
      const call = await api<Call>(path, {
        method: "POST",
        body: JSON.stringify({
          ...body,
          clientId: device.current,
          cameraEnabled: Boolean(videos.current.camera),
        }),
      });
      if (!alive.current) {
        clearMedia(false);
        return;
      }
      generation.current++;
      current.current = call.id;
      lastHeartbeat.current = Date.now();
      lastSync.current = Date.now();
      setCurrentId(call.id);
      setCalls((old) => [call, ...old.filter((item) => item.id !== call.id)]);
      setMinimized(false);
      reconcile(call);
      imChanged();
      syncNow.current();
    } catch (e) {
      const joinedCall = current.current;
      if (joinedCall !== undefined) {
        void api(`/im/calls/${joinedCall}/leave`, {
          method: "POST",
          body: JSON.stringify({ clientId: device.current }),
        }).catch(() => {});
      }
      clearMedia();
      if (alive.current) message.error((e as Error).message);
    } finally {
      busyRef.current = false;
      if (alive.current) setBusy(false);
    }
  }

  function start(conversationId: number, memberIds?: number[], mode: CallMode = "AUDIO") {
    const existing = calls.find(
      (call) => call.conversationId === conversationId && call.status === "OPEN",
    );
    if (existing) void connect(`/im/calls/${existing.id}/join`, {});
    else
      void connect(
        "/im/calls/start",
        { conversationId, mode, ...(memberIds ? { memberIds } : {}) },
        mode === "VIDEO",
      );
  }

  /** 已接听者可在不关闭当前音频流的情况下邀请其他群成员。 */
  async function inviteMembers(memberIds: number[]) {
    const id = current.current;
    if (id === undefined || inviteBusy || !memberIds.length) return;
    setInviteBusy(true);
    try {
      const updated = await api<Call>(`/im/calls/${id}/invite`, {
        method: "POST",
        body: JSON.stringify({ clientId: device.current, memberIds }),
      });
      if (!alive.current || current.current !== id) return;
      setCalls((old) => [updated, ...old.filter((call) => call.id !== id)]);
      setInviteOpen(false);
      message.success("已发送通话邀请");
      imChanged();
      syncNow.current();
    } catch (error) {
      if (alive.current) message.error((error as Error).message);
    } finally {
      if (alive.current) setInviteBusy(false);
    }
  }

  async function leave(id: number) {
    if (current.current === id) clearMedia();
    setCalls((old) => old.filter((c) => c.id !== id));
    try {
      await api(`/im/calls/${id}/leave`, {
        method: "POST",
        body: JSON.stringify({ clientId: device.current }),
      });
      imChanged();
    } catch (e) {
      message.error((e as Error).message);
    } finally {
      syncNow.current();
    }
  }

  function toggleMute() {
    muteRef.current = !muteRef.current;
    media.current?.getAudioTracks().forEach((track) => {
      track.enabled = !muteRef.current;
    });
    setMuted(muteRef.current);
  }

  /**
   * 只同步开关，不上传画面。队列避免屏幕停止事件与手动开关交错时，旧状态覆盖新状态。
   * 每次同步绑定当前通话和设备，离开后排队请求自动失效。
   */
  function publishMedia(id: number) {
    const version = generation.current;
    const clientId = device.current;
    mediaPublishQueue.current = mediaPublishQueue.current
      .then(async () => {
        if (current.current !== id || generation.current !== version) return;
        await api(`/im/calls/${id}/media`, {
          method: "POST",
          body: JSON.stringify({
            clientId,
            cameraEnabled: Boolean(videos.current.camera),
            screenSharing: Boolean(videos.current.screen),
          }),
        });
      })
      .catch(() => {
        // 同步周期会根据实际轨道状态补发，不影响已建立的媒体连接。
      });
    return mediaPublishQueue.current;
  }

  /** 浏览器停止共享、摄像头断开时主动释放轨道，并通知其余通话成员更新画面。 */
  function watchVideoEnd(kind: VideoKind, stream: MediaStream) {
    stream.getVideoTracks()[0]?.addEventListener(
      "ended",
      () => {
        if (videos.current[kind] !== stream) return;
        void setVideo(kind, undefined).catch(() => {});
      },
      { once: true },
    );
  }

  /** 更新单路视频的轨道，独立于另一条视频轨道和麦克风。尚未协商的连接会在 bindLocalTracks 中读取最新状态。 */
  async function setVideo(kind: VideoKind, stream: MediaStream | undefined) {
    const old = videos.current[kind];
    const id = current.current;
    videos.current = { ...videos.current, [kind]: stream };
    setLocalVideo(videos.current);
    old?.getTracks().forEach((track) => track.stop());
    if (stream) watchVideoEnd(kind, stream);
    const track = stream?.getVideoTracks()[0] || null;
    // 在每条连接的信令队列中替换轨道，避免与正在进行的 offer/answer 同时修改。
    const replacements = [...peers.current.values()].map((peer) =>
      enqueue(peer, async () => {
        const slots = peer.pc
          .getTransceivers()
          .filter((slot) => slot.receiver.track.kind === "video");
        await slots[kind === "camera" ? 0 : 1]?.sender.replaceTrack(track);
      }),
    );
    if (id !== undefined) void publishMedia(id);
    await Promise.all(replacements);
  }

  /** 原生屏幕选择器只能由点击事件触发；应用无法自行选择或授权用户屏幕。 */
  async function toggleVideo(kind: VideoKind) {
    const id = current.current;
    if (id === undefined || mediaBusyRef.current) return;
    const version = generation.current;
    mediaBusyRef.current = true;
    setMediaBusy(kind);
    let stream: MediaStream | undefined;
    try {
      if (videos.current[kind]) {
        await setVideo(kind, undefined);
        return;
      }
      if (kind === "screen") {
        if (!navigator.mediaDevices?.getDisplayMedia)
          throw new Error("当前浏览器不支持共享屏幕，请使用 HTTPS 或本机地址打开");
        stream = await navigator.mediaDevices.getDisplayMedia({
          video: { frameRate: { ideal: 15, max: 20 } },
          audio: false,
        });
      } else {
        stream = await navigator.mediaDevices.getUserMedia({
          video: {
            width: { ideal: 1280 },
            height: { ideal: 720 },
            frameRate: { ideal: 20, max: 30 },
          },
          audio: false,
        });
      }
      // 用户选择设备期间可能已经挂断，及时释放新获取的轨道，避免后台继续采集。
      if (
        !alive.current ||
        current.current !== id ||
        generation.current !== version ||
        stream.getVideoTracks()[0]?.readyState !== "live"
      ) {
        stream.getTracks().forEach((track) => track.stop());
        return;
      }
      await setVideo(kind, stream);
    } catch (error) {
      stream?.getTracks().forEach((track) => track.stop());
      if (current.current === id && generation.current === version) {
        if (error instanceof DOMException && error.name === "NotAllowedError") {
          message.info(kind === "screen" ? "已取消屏幕共享或未授权" : "未获得摄像头权限");
        } else {
          message.error((error as Error).message || "无法连接媒体设备");
        }
      }
    } finally {
      if (generation.current === version) {
        mediaBusyRef.current = false;
        setMediaBusy(undefined);
      }
    }
  }

  // 来电提示音仅在浏览器允许音频播放时响起；来电卡片始终可见。
  useEffect(() => {
    if (!incoming) return;
    let context: AudioContext | undefined;
    let timer: number | undefined;
    try {
      context = new AudioContext();
      const ring = () => {
        if (!context || context.state !== "running") return;
        const tone = context.createOscillator();
        const gain = context.createGain();
        tone.frequency.value = 480;
        gain.gain.value = 0.07;
        tone.connect(gain);
        gain.connect(context.destination);
        tone.start();
        tone.stop(context.currentTime + 0.35);
      };
      void context
        .resume()
        .then(ring)
        .catch(() => {});
      timer = window.setInterval(ring, 2500);
    } catch {
      /* 浏览器可能禁止自动播放，仍保留可见来电界面。 */
    }
    return () => {
      window.clearInterval(timer);
      if (context) void context.close().catch(() => {});
    };
  }, [incoming ? incoming.id : undefined]);

  const connectedPeers =
    active?.participants.filter((p) => p.id !== userId && peerStates[peerKey(p)] === "connected")
      .length || 0;
  const videoMode = active?.mode === "VIDEO" || Boolean(localVideo.camera);
  const hasScreen =
    Boolean(localVideo.screen) ||
    active?.participants.some((person) => person.id !== userId && person.screenSharing);
  const showStage = videoMode || hasScreen;
  return (
    <VoiceContext.Provider
      value={{ calls, currentId, busy, start, show: () => setMinimized(false) }}
    >
      {children}
      {recording.dialogs}
      <div className="imVoiceAudio">
        {Object.entries(remoteAudio).map(([key, value]) => (
          <AudioStream key={key} remote={value} />
        ))}
      </div>
      {incoming && (
        <CallWindow
          key={`incoming-${incoming.id}`}
          title={
            incoming.group
              ? incoming.mode === "VIDEO"
                ? "群视频通话邀请"
                : "群语音通话邀请"
              : incoming.mode === "VIDEO"
                ? "视频来电"
                : "语音来电"
          }
          width={380}
        >
          <div className="imVoicePanel">
            <Avatar
              size={72}
              src={(incoming.inviter || incoming.initiator).avatar || undefined}
              icon={incoming.mode === "VIDEO" ? <VideoCameraOutlined /> : <PhoneOutlined />}
            />
            <Title level={4}>{(incoming.inviter || incoming.initiator).name}</Title>
            <Text type="secondary">
              {incoming.group
                ? `邀请你加入「${incoming.name}」${incoming.mode === "VIDEO" ? "视频" : "语音"}通话`
                : `邀请你进行${incoming.mode === "VIDEO" ? "视频" : "语音"}通话`}
            </Text>
            {incoming.minutes?.state === "RECORDING" && (
              <Tag color="red">本次通话已开启 AI 纪要</Tag>
            )}
            <div className="imVoiceActions">
              <Button danger onClick={() => void leave(incoming.id)} loading={busy}>
                拒接
              </Button>
              <Button
                type={incoming.mode === "VIDEO" ? "default" : "primary"}
                icon={<PhoneOutlined />}
                loading={busy}
                onClick={() => void connect(`/im/calls/${incoming.id}/join`, {})}
              >
                {incoming.mode === "VIDEO" ? "仅语音接听" : incoming.group ? "加入通话" : "接听"}
              </Button>
              {incoming.mode === "VIDEO" && (
                <Button
                  type="primary"
                  icon={<VideoCameraOutlined />}
                  loading={busy}
                  onClick={() => void connect(`/im/calls/${incoming.id}/join`, {}, true)}
                >
                  视频接听
                </Button>
              )}
            </div>
          </div>
        </CallWindow>
      )}
      {active && minimized && (
        <Button
          className="imVoiceFloating"
          type="primary"
          icon={videoMode ? <VideoCameraOutlined /> : <PhoneOutlined />}
          onClick={() => setMinimized(false)}
        >
          {recording.status} {active.name} · {duration(active.connectedAt, now)} {muted ? " · 已静音" : ""}
          {localVideo.screen ? " · 共享中" : ""}
          {active.minutes?.state === "RECORDING" ? " · 纪要记录中" : ""}
        </Button>
      )}
      {active && (
        <CallWindow
          key={`active-${active.id}`}
          title={`${active.group ? "群" : "个人"}${videoMode ? "视频" : "语音"}通话`}
          width={showStage ? 760 : 420}
          hidden={minimized}
        >
          <div className="imVoicePanel">
            {!showStage && (
              <Avatar
                size={72}
                src={active.avatar || undefined}
                icon={active.group ? <TeamOutlined /> : <PhoneOutlined />}
              />
            )}
            <Title level={4}>{active.name}</Title>
            <Tag color={connectedPeers ? "green" : "blue"}>
              {connectedPeers
                ? `通话中 · ${duration(active.connectedAt, now)}`
                : active.participants.length > 1
                  ? "正在建立媒体连接"
                  : "等待成员接听"}
            </Tag>
            {showStage && (
              <CallMediaStage
                participants={active.participants}
                userId={userId}
                local={localVideo}
                remote={remoteVideo}
                videoMode={videoMode}
              />
            )}
            <div className="imVoiceParticipants">
              {active.participants.map((person) => (
                <div key={peerKey(person)} className="imVoiceParticipant">
                  <Avatar size={34} src={person.avatar || undefined}>
                    {Array.from(person.name)[0]}
                  </Avatar>
                  <Text strong>
                    {person.name}
                    {person.id === userId ? "（我）" : ""}
                  </Text>
                  <Tag
                    color={
                      person.id === userId || peerStates[peerKey(person)] === "connected"
                        ? "green"
                        : "default"
                    }
                  >
                    {person.id === userId
                      ? muted
                        ? "已静音"
                        : "已加入"
                      : peerStates[peerKey(person)] === "connected"
                        ? "已连接"
                        : peerStates[peerKey(person)] === "failed"
                          ? "连接失败"
                          : "连接中"}
                  </Tag>
                </div>
              ))}
              {/* 未接听的受邀者单独展示，不参与 WebRTC 协商。 */}
              {(active.invitees || []).map((person) => (
                <div key={person.id} className="imVoiceParticipant imVoiceInvitee">
                  <Avatar size={34} src={person.avatar || undefined}>
                    {Array.from(person.name)[0]}
                  </Avatar>
                  <Text>{person.name}</Text>
                  <Tag>
                    {person.state === "DECLINED"
                      ? "已拒接"
                      : person.state === "LEFT"
                        ? "已离开"
                        : epoch(person.ringUntil || active.ringUntil) > now
                          ? "等待接听"
                          : "未接听"}
                  </Tag>
                </div>
              ))}
            </div>
            <MeetingControls
              callId={active.id}
              clientId={device.current}
              host={active.initiator.id === userId}
              status={active.minutes}
              capture={meetingCapture}
              onUpdate={(minutes) => {
                setCalls((old) =>
                  old.map((call) => (call.id === active.id ? { ...call, minutes } : call)),
                );
                syncNow.current();
              }}
              onOpen={() => setMinutesDetail(active.id)}
            />
            <div className="imVoiceActions">
              {recording.controls}
              {active.group && (
                <Button icon={<UserAddOutlined />} onClick={() => setInviteOpen(true)}>
                  邀请成员
                </Button>
              )}
              <Button
                icon={muted ? <AudioMutedOutlined /> : <AudioOutlined />}
                onClick={toggleMute}
              >
                {muted ? "取消静音" : "静音"}
              </Button>
              <Button
                icon={localVideo.camera ? <VideoCameraOutlined /> : <VideoCameraAddOutlined />}
                type={localVideo.camera ? "primary" : "default"}
                loading={mediaBusy === "camera"}
                disabled={mediaBusy !== undefined && mediaBusy !== "camera"}
                onClick={() => void toggleVideo("camera")}
              >
                {localVideo.camera ? "关闭摄像头" : "开启摄像头"}
              </Button>
              <Button
                icon={<DesktopOutlined />}
                type={localVideo.screen ? "primary" : "default"}
                loading={mediaBusy === "screen"}
                disabled={mediaBusy !== undefined && mediaBusy !== "screen"}
                onClick={() => void toggleVideo("screen")}
              >
                {localVideo.screen ? "停止共享" : "共享屏幕"}
              </Button>
              <Button
                danger
                type="primary"
                icon={<PhoneOutlined />}
                onClick={() => void leave(active.id)}
              >
                挂断
              </Button>
              <Button icon={<MinusOutlined />} onClick={() => setMinimized(true)}>
                最小化
              </Button>
            </div>
          </div>
        </CallWindow>
      )}
      {minutesDetail !== undefined && (
        <MeetingMinutesDialog
          key={minutesDetail}
          callId={minutesDetail}
          onClose={() => setMinutesDetail(undefined)}
        />
      )}
      {active?.group && inviteOpen && (
        <GroupCallPicker
          key={`invite-${active.id}`}
          mode="invite"
          groupId={active.conversationId}
          userId={userId}
          confirming={inviteBusy}
          excludedIds={[
            ...active.participants.map((member) => member.id),
            ...(active.invitees || [])
              .filter(
                (member) =>
                  member.state === "INVITED" && epoch(member.ringUntil || active.ringUntil) > now,
              )
              .map((member) => member.id),
          ]}
          onClose={() => {
            if (!inviteBusy) setInviteOpen(false);
          }}
          onStart={(ids) => void inviteMembers(ids)}
        />
      )}
    </VoiceContext.Provider>
  );
}
