package com.researchhub.im;

import com.researchhub.auth.AuthService;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.*;
import org.springframework.web.socket.handler.*;

/**
 * 每个已登录浏览器维护一条 WebSocket 连接。通知只是提示客户端同步，正文只在 HTTP 接口返回；
 * Redis 会话、账号启用状态及认证版本持续校验，避免旧连接收到注销后的消息。
 */
@Component
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class ImSocket extends TextWebSocketHandler {

  private record Connection(WebSocketSession socket, long user, String sessionHash, long version) {}

  private final Map<String, Connection> connections = new ConcurrentHashMap<>();
  private final AuthService auth;
  private final ImPresence presence;

  public ImSocket(AuthService auth, ImPresence presence) {
    this.auth = auth;
    this.presence = presence;
  }

  @Override
  public void afterConnectionEstablished(WebSocketSession session) throws Exception {
    long user = (long) session.getAttributes().get("userId");
    var connection = new Connection(
      new ConcurrentWebSocketSessionDecorator(session, 5000, 32768),
      user,
      (String) session.getAttributes().get("sessionHash"),
      (long) session.getAttributes().get("authVersion")
    );
    if (
      connections
        .values()
        .stream()
        .filter(c -> c.user() == user)
        .count() >= 8
    ) {
      session.close(CloseStatus.POLICY_VIOLATION);
      return;
    }
    connections.put(session.getId(), connection);
    if (push(connection, "ready")) presence.touch(user, session.getId());
  }

  /** 前端通过 REST 发送消息，此连接只接收通知及轻量心跳。 */
  @Override
  protected void handleTextMessage(WebSocketSession session, TextMessage message) {
    var c = connections.get(session.getId());
    if (c == null) return;
    if ("ping".equals(message.getPayload()) && push(c, "heartbeat")) presence.touch(
      c.user(),
      session.getId()
    );
  }

  private boolean push(Connection c, String type) {
    try {
      if (!c.socket().isOpen() || !auth.streamAuthorized(c.sessionHash(), c.user(), c.version())) {
        close(c);
        return false;
      }
      c.socket().sendMessage(new TextMessage("{\"type\":\"" + type + "\"}"));
      return true;
    } catch (Exception e) {
      close(c);
      return false;
    }
  }

  /** Redis 广播可能重复或丢失，收到后客户端从数据库重新同步自己的会话。 */
  public void notifyUser(long user) {
    for (var c : connections.values()) if (c.user() == user) push(c, "changed");
  }

  @Scheduled(fixedDelay = 15000)
  public void heartbeat() {
    for (var c : connections.values()) {
      if (push(c, "heartbeat")) try {
        presence.touch(c.user(), c.socket().getId());
      } catch (RuntimeException e) {
        close(c);
      }
    }
  }

  private void close(Connection c) {
    connections.remove(c.socket().getId(), c);
    try {
      c.socket().close();
    } catch (Exception ignored) {}
    try {
      presence.disconnect(c.user(), c.socket().getId());
    } catch (RuntimeException ignored) {}
  }

  @Override
  public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
    var c = connections.remove(session.getId());
    if (c != null) try {
      presence.disconnect(c.user(), session.getId());
    } catch (RuntimeException ignored) {}
  }

  @Override
  public void handleTransportError(WebSocketSession session, Throwable error) {
    var c = connections.get(session.getId());
    if (c != null) close(c);
  }
}
