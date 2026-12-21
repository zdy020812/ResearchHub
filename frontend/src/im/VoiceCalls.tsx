import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from "react";
import { Avatar, Button, Tag, Typography, message } from "antd";
import {
  AudioMutedOutlined,
  AudioOutlined,
  PhoneOutlined,
  TeamOutlined,
  MinusOutlined,
  UserAddOutlined,
} from "@ant-design/icons";
import { api } from "../api";
import { IM_CHANGED, imChanged, type Member } from "./types";
import CallWindow from "./CallWindow";
import GroupCallPicker from "./GroupCallPicker";

const { Title, Text } = Typography;
type Participant = Member & { clientId: string };
type Call = {
  id: number;
  conversationId: number;
  group: boolean;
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
  invitees?: (Member & { state: "INVITED" | "DECLINED" | "LEFT"; ringUntil?: string })[];
};
type Signal = {
  id: number;
  call_id: number;
  from_user: number;
  from_client: string;
  kind: "OFFER" | "ANSWER" | "ICE";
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
  start: (conversationId: number, memberIds?: number[]) => void;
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
 * 在登录后的应用布局中持有麦克风、PeerConnection 和来电窗口，页面导航不会中断通话。
 * 每个群成员之间形成一条 WebRTC 音频连接；所有信令仍走鉴权的消息服务。
 */
export function VoiceCallProvider({ userId, children }: { userId: number; children: ReactNode }) {
  const device = useRef(crypto.randomUUID());
  const [calls, setCalls] = useState<Call[]>([]);
  const [currentId, setCurrentId] = useState<number>();
  const [busy, setBusy] = useState(false);
  const [muted, setMuted] = useState(false);
  const [minimized, setMinimized] = useState(false);
  const [inviteOpen, setInviteOpen] = useState(false);
  const [inviteBusy, setInviteBusy] = useState(false);
  const [now, setNow] = useState(Date.now());
  const [peerStates, setPeerStates] = useState<Record<string, RTCPeerConnectionState>>({});
  const [remoteAudio, setRemoteAudio] = useState<Record<string, RemoteAudio>>({});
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

  /** 释放本地媒体和远端连接，确保挂断、退出登录及卸载页面都会关闭麦克风。 */
  function clearMedia(updateUi = true) {
    generation.current++;
    current.current = undefined;
    for (const peer of peers.current.values()) peer.pc.close();
    peers.current.clear();
    media.current?.getTracks().forEach((track) => track.stop());
    media.current = undefined;
    muteRef.current = false;
    if (updateUi && alive.current) {
      setCurrentId(undefined);
      setMuted(false);
      setMinimized(false);
      setInviteOpen(false);
      setInviteBusy(false);
      setPeerStates({});
      setRemoteAudio({});
    }
  }

  /** 浏览器权限申请源于用户主动点击。只有用户实际获得麦克风后才发起来电或接听。 */
  async function prepare() {
    if (!navigator.mediaDevices?.getUserMedia || typeof RTCPeerConnection === "undefined") {
      throw new Error("当前浏览器无法使用麦克风，请通过 HTTPS 或本机 localhost 打开平台");
    }
    try {
      iceServers.current = await api<RTCIceServer[]>("/im/calls/config");
      media.current = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
        video: false,
      });
      if (!alive.current) {
        clearMedia(false);
        throw new Error("通话页面已关闭");
      }
    } catch (e) {
      if (e instanceof DOMException) {
        throw new Error(
          e.name === "NotAllowedError"
            ? "请允许浏览器使用麦克风后再试"
            : "无法使用麦克风，请检查设备和权限",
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

  function offer(peer: Peer, restart = false) {
    return enqueue(peer, async () => {
      if (peer.pc.signalingState !== "stable") return;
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
    media.current?.getAudioTracks().forEach((track) => pc.addTrack(track, media.current!));
    const received = new MediaStream();
    pc.ontrack = ({ track }) => {
      received.addTrack(track);
      if (peers.current.get(key) === peer)
        setRemoteAudio((old) => ({ ...old, [key]: { stream: received, name: remote.name } }));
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
            message.info("语音通话已结束");
          } else {
            reconcile(call);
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
          message.warning("语音通话连接已超时");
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
  async function connect(path: string, body: object) {
    if (busyRef.current) return;
    if (current.current !== undefined) {
      setMinimized(false);
      message.info("您正在进行语音通话");
      return;
    }
    busyRef.current = true;
    setBusy(true);
    generation.current++;
    try {
      await prepare();
      // 每次接听使用新的浏览器连接标识；快速离开再加入时，其他成员也会重建对应 PeerConnection。
      generation.current++;
      device.current = crypto.randomUUID();
      cursor.current = 0;
      const call = await api<Call>(path, {
        method: "POST",
        body: JSON.stringify({ ...body, clientId: device.current }),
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

  function start(conversationId: number, memberIds?: number[]) {
    const existing = calls.find(
      (call) => call.conversationId === conversationId && call.status === "OPEN",
    );
    if (existing) void connect(`/im/calls/${existing.id}/join`, {});
    else void connect("/im/calls/start", { conversationId, ...(memberIds ? { memberIds } : {}) });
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
  return (
    <VoiceContext.Provider
      value={{ calls, currentId, busy, start, show: () => setMinimized(false) }}
    >
      {children}
      <div className="imVoiceAudio">
        {Object.entries(remoteAudio).map(([key, value]) => (
          <AudioStream key={key} remote={value} />
        ))}
      </div>
      {incoming && (
        <CallWindow
          key={`incoming-${incoming.id}`}
          title={incoming.group ? "群语音通话邀请" : "语音来电"}
          width={380}
        >
          <div className="imVoicePanel">
            <Avatar
              size={72}
              src={(incoming.inviter || incoming.initiator).avatar || undefined}
              icon={<PhoneOutlined />}
            />
            <Title level={4}>{(incoming.inviter || incoming.initiator).name}</Title>
            <Text type="secondary">
              {incoming.group ? `邀请你加入「${incoming.name}」语音通话` : "邀请你进行语音通话"}
            </Text>
            <div className="imVoiceActions">
              <Button danger onClick={() => void leave(incoming.id)} loading={busy}>
                拒接
              </Button>
              <Button
                type="primary"
                icon={<PhoneOutlined />}
                loading={busy}
                onClick={() => void connect(`/im/calls/${incoming.id}/join`, {})}
              >
                {incoming.group ? "加入通话" : "接听"}
              </Button>
            </div>
          </div>
        </CallWindow>
      )}
      {active && minimized && (
        <Button
          className="imVoiceFloating"
          type="primary"
          icon={<PhoneOutlined />}
          onClick={() => setMinimized(false)}
        >
          {active.name} · {duration(active.connectedAt, now)} {muted ? " · 已静音" : ""}
        </Button>
      )}
      {active && (
        <CallWindow
          key={`active-${active.id}`}
          title={active.group ? "群语音通话" : "个人语音通话"}
          width={420}
          hidden={minimized}
        >
          <div className="imVoicePanel">
            <Avatar
              size={72}
              src={active.avatar || undefined}
              icon={active.group ? <TeamOutlined /> : <PhoneOutlined />}
            />
            <Title level={4}>{active.name}</Title>
            <Tag color={connectedPeers ? "green" : "blue"}>
              {connectedPeers
                ? `通话中 · ${duration(active.connectedAt, now)}`
                : active.participants.length > 1
                  ? "正在建立语音连接"
                  : "等待成员接听"}
            </Tag>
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
            <div className="imVoiceActions">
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
