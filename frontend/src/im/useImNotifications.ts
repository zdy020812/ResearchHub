import { useEffect, useState } from "react";
import { api } from "../api";
import { type Badge, IM_CHANGED, imChanged } from "./types";

/**
 * 登录后的全局连接。消息内容仍走已鉴权 REST 接口，WebSocket 只提示重新同步。
 * 断线时指数退避重连，并在联网、重新聚焦及定时同步时补偿未收到的通知。
 */
export default function useImNotifications(userId?: number) {
  const [badge, setBadge] = useState<Badge>({ unread: 0, requests: 0 });
  const [connected, setConnected] = useState(false);

  useEffect(() => {
    if (!userId) {
      setBadge({ unread: 0, requests: 0 });
      setConnected(false);
      return;
    }
    let active = true;
    let socket: WebSocket | undefined;
    let retry = 1000;
    let timer: number | undefined;
    let refreshTimer: number | undefined;
    let lastNotice = 0;
    function refresh() {
      window.clearTimeout(refreshTimer);
      refreshTimer = window.setTimeout(() => {
        void api<Badge>("/im/badge")
          .then((data) => {
            if (active) setBadge(data);
          })
          .catch(() => {});
      }, 80);
    }
    function connect() {
      if (!active) return;
      try {
        const scheme = location.protocol === "https:" ? "wss:" : "ws:";
        socket = new WebSocket(scheme + "//" + location.host + "/api/im/socket");
        // 握手成功后还需等待服务端 ready，才将连接显示为实时在线。
        const connection = socket;
        connection.onopen = () => {
          lastNotice = Date.now();
        };
        connection.onmessage = (event) => {
          if (!active) return;
          try {
            const notice = JSON.parse(event.data);
            lastNotice = Date.now();
            if (notice.type === "ready") {
              retry = 1000;
              setConnected(true);
            }
            if (notice.type === "changed" || notice.type === "ready") imChanged();
          } catch {
            /* 只识别服务端约定的通知格式。 */
          }
        };
        connection.onclose = () => {
          if (!active) return;
          setConnected(false);
          refresh();
          timer = window.setTimeout(connect, retry);
          retry = Math.min(15000, retry * 2);
        };
        connection.onerror = () => connection.close();
      } catch {
        timer = window.setTimeout(connect, retry);
        retry = Math.min(15000, retry * 2);
      }
    }
    connect();
    refresh();
    // 服务端每15秒发送心跳。长时间没有收到任何帧时主动重连，避免网络半断开。
    const poll = window.setInterval(() => {
      if (socket?.readyState === WebSocket.OPEN && Date.now() - lastNotice > 45000) socket.close();
      imChanged();
    }, 15000);
    window.addEventListener(IM_CHANGED, refresh);
    window.addEventListener("focus", imChanged);
    window.addEventListener("online", imChanged);
    return () => {
      active = false;
      setConnected(false);
      window.clearTimeout(timer);
      window.clearTimeout(refreshTimer);
      window.clearInterval(poll);
      window.removeEventListener(IM_CHANGED, refresh);
      window.removeEventListener("focus", imChanged);
      window.removeEventListener("online", imChanged);
      socket?.close();
    };
  }, [userId]);
  return { badge, connected };
}
