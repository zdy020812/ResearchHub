import { useEffect, useRef, useState } from "react";
import { useLocation, useNavigate } from "react-router-dom";
import { notification } from "antd";
import { api } from "../api";
import { type Badge, IM_CHANGED, imChanged } from "./types";

/**
 * 登录后的全局连接。消息内容仍走已鉴权 REST 接口，WebSocket 只提示重新同步。
 * 断线时指数退避重连，并在联网、重新聚焦及定时同步时补偿未收到的通知。
 */
export default function useImNotifications(userId?: number) {
  const [badge, setBadge] = useState<Badge>({ unread: 0, requests: 0 });
  const [connected, setConnected] = useState(false);
  const navigate = useNavigate();
  const location = useLocation();
  const locationRef = useRef(location);
  locationRef.current = location;
  const navigateRef = useRef(navigate);
  navigateRef.current = navigate;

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
    let refreshVersion = 0;
    // 一条未读提及只弹出一次，重连和定时刷新不会重复打扰当前登录会话。
    const seenMentions = new Set<number>();
    const notificationKeys = new Set<string>();
    function refresh() {
      window.clearTimeout(refreshTimer);
      const version = ++refreshVersion;
      refreshTimer = window.setTimeout(() => {
        void api<Badge>("/im/badge")
          .then((data) => {
            if (!active || version !== refreshVersion) return;
            setBadge(data);
            const unread = data.mentionNotices || [];
            const unreadIds = new Set(unread.map((item) => item.messageId));
            // 提及已读、撤回或本人删除后，关闭对应的全局提示。
            for (const key of notificationKeys) {
              if (!unreadIds.has(Number(key.split("-").at(-1)))) {
                notification.destroy(key);
                notificationKeys.delete(key);
              }
            }
            for (const item of [...unread].reverse()) {
              if (seenMentions.has(item.messageId)) continue;
              seenMentions.add(item.messageId);
              const current = locationRef.current;
              if (
                !document.hidden &&
                current.pathname === "/messages" &&
                Number(new URLSearchParams(current.search).get("group")) === item.conversationId
              )
                continue;
              const key = `im-mention-${userId}-${item.messageId}`;
              notificationKeys.add(key);
              notification.info({
                key,
                message: `${item.senderName || "群成员"} @了你`,
                description: `${item.groupName} · 点击查看群消息`,
                placement: "topRight",
                duration: 6,
                className: "imMentionNotification",
                onClick: () => {
                  notification.destroy(key);
                  navigateRef.current(`/messages?group=${item.conversationId}`);
                },
                onClose: () => notificationKeys.delete(key),
              });
            }
          })
          .catch(() => {});
      }, 80);
    }
    function connect() {
      if (!active) return;
      try {
        const scheme = window.location.protocol === "https:" ? "wss:" : "ws:";
        socket = new WebSocket(scheme + "//" + window.location.host + "/api/im/socket");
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
      for (const key of notificationKeys) notification.destroy(key);
    };
  }, [userId]);
  return { badge, connected };
}
