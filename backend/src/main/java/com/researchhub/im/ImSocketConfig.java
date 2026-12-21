package com.researchhub.im;

import com.researchhub.auth.AuthService;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.*;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.*;
import org.springframework.web.socket.*;
import org.springframework.web.socket.config.annotation.*;
import org.springframework.web.socket.server.HandshakeInterceptor;

/** 配置 WebSocket 握手及跨实例通知，浏览器 Origin 白名单沿用现有 API 配置。 */
@Configuration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableWebSocket
public class ImSocketConfig implements WebSocketConfigurer {

  private final ImSocket socket;
  private final AuthService auth;
  private final String[] origins;

  public ImSocketConfig(
    ImSocket socket,
    AuthService auth,
    @Value("${app.allowed-origins}") String origins
  ) {
    this.socket = socket;
    this.auth = auth;
    this.origins = Arrays.stream(origins.split(",")).map(String::trim).toArray(String[]::new);
  }

  @Override
  public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
    registry.addHandler(socket, "/api/im/socket").setAllowedOrigins(origins).addInterceptors(
      new HandshakeInterceptor() {
        @Override
        public boolean beforeHandshake(
          ServerHttpRequest request,
          ServerHttpResponse response,
          WebSocketHandler handler,
          Map<String, Object> attrs
        ) {
          if (
            !(request instanceof ServletServerHttpRequest servlet) ||
            !(response instanceof ServletServerHttpResponse reply) ||
            !Arrays.asList(origins).contains(request.getHeaders().getOrigin())
          ) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
          }
          try {
            var r = servlet.getServletRequest();
            var user =
              r.getAttribute("currentUser") == null
                ? auth.authenticate(r, reply.getServletResponse())
                : auth.current(r);
            attrs.put("userId", user.id);
            attrs.put("authVersion", user.authVersion);
            // 连接属性保留哈希而非原始 Cookie，后续校验沿用现有长连接鉴权。
            attrs.put("sessionHash", AuthService.hash(AuthService.cookieValue(r, "rh_session")));
            return true;
          } catch (RuntimeException e) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
          }
        }

        @Override
        public void afterHandshake(
          ServerHttpRequest r,
          ServerHttpResponse response,
          WebSocketHandler handler,
          Exception e
        ) {}
      }
    );
  }

  @Bean
  RedisMessageListenerContainer imListener(
    RedisConnectionFactory factory,
    @Value("${app.redis-prefix}") String namespace
  ) {
    var container = new RedisMessageListenerContainer();
    container.setConnectionFactory(factory);
    container.addMessageListener(
      (message, pattern) -> {
        try {
          socket.notifyUser(Long.parseLong(new String(message.getBody(), StandardCharsets.UTF_8)));
        } catch (NumberFormatException ignored) {}
      },
      new ChannelTopic(namespace + "im:events")
    );
    return container;
  }
}
