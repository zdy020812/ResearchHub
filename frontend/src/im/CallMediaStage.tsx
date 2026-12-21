import { useEffect, useRef } from "react";
import { Avatar, Button } from "antd";
import { ExpandOutlined, VideoCameraOutlined, DesktopOutlined } from "@ant-design/icons";
import type { Member } from "./types";

/** 摄像头和屏幕分别对应两条视频轨道，同一成员可以同时发送两种画面。 */
export type VideoKind = "camera" | "screen";
export type VideoStreams = Partial<Record<VideoKind, MediaStream>>;
export type MediaParticipant = Member & {
  clientId: string;
  cameraEnabled: boolean;
  screenSharing: boolean;
};

type TileProps = {
  person: MediaParticipant;
  kind: VideoKind;
  stream?: MediaStream;
  enabled: boolean;
  local: boolean;
};

/** 画面独立挂载，统一静音以避免与专用远端音频播放器重复播放。 */
function MediaTile({ person, kind, stream, enabled, local }: TileProps) {
  const video = useRef<HTMLVideoElement>(null);
  const screen = kind === "screen";
  const name = person.name + (local ? "（我）" : "");
  useEffect(() => {
    const element = video.current;
    if (!element || !stream || !enabled) return;
    element.srcObject = stream;
    void element.play().catch(() => {});
    return () => {
      element.srcObject = null;
    };
  }, [stream, enabled]);

  return (
    <div className={`imMediaTile ${screen ? "imMediaScreen" : "imMediaCamera"}`}>
      {enabled && stream ? (
        <video
          ref={video}
          autoPlay
          playsInline
          muted
          aria-label={`${name}的${screen ? "共享屏幕" : "摄像头"}`}
          className={local && !screen ? "imMediaMirror" : undefined}
          data-media-kind={kind}
        />
      ) : (
        <div className="imMediaPlaceholder">
          <Avatar size={44} src={person.avatar || undefined}>
            {Array.from(person.name)[0]}
          </Avatar>
          <span>{enabled ? "等待画面连接" : "摄像头已关闭"}</span>
        </div>
      )}
      <div className="imMediaCaption">
        {screen ? <DesktopOutlined /> : <VideoCameraOutlined />}
        <span>
          {name}
          {screen ? " · 共享屏幕" : ""}
        </span>
        {stream &&
          enabled &&
          typeof HTMLVideoElement.prototype.requestFullscreen === "function" && (
            <Button
              type="text"
              size="small"
              icon={<ExpandOutlined />}
              aria-label={`全屏查看${name}的画面`}
              onClick={() => void video.current?.requestFullscreen().catch(() => {})}
            />
          )}
      </div>
    </div>
  );
}

/** 共享屏幕优先展示完整内容，摄像头采用自适应网格；语音接听者显示头像。 */
export default function CallMediaStage({
  participants,
  userId,
  local,
  remote,
  videoMode,
}: {
  participants: MediaParticipant[];
  userId: number;
  local: VideoStreams;
  remote: Record<string, VideoStreams>;
  videoMode: boolean;
}) {
  const streams = (person: MediaParticipant) =>
    person.id === userId ? local : remote[`${person.id}:${person.clientId}`] || {};
  const isSharing = (person: MediaParticipant) =>
    person.id === userId ? Boolean(local.screen) : person.screenSharing;
  return (
    <div className="imMediaStage">
      {participants.filter(isSharing).map((person) => (
        <MediaTile
          key={`screen-${person.id}`}
          person={person}
          kind="screen"
          enabled
          local={person.id === userId}
          stream={streams(person).screen}
        />
      ))}
      {videoMode && (
        <div className="imMediaGrid">
          {participants.map((person) => (
            <MediaTile
              key={`camera-${person.id}`}
              person={person}
              kind="camera"
              enabled={person.id === userId ? Boolean(local.camera) : person.cameraEnabled}
              local={person.id === userId}
              stream={streams(person).camera}
            />
          ))}
        </div>
      )}
    </div>
  );
}
