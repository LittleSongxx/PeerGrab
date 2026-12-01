package com.peergrab.web.realtime;

import com.peergrab.core.service.identity.AuthSessionService;
import com.peergrab.core.service.identity.UserQueryService;
import com.peergrab.core.integration.auth.WsTicketService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import java.util.Map;
import java.util.Optional;

/**
 * WebSocket 握手鉴权：优先消费一次性 ticket，过渡期才允许 ?token= 旧协议。
 *
 * <p>浏览器原生 WebSocket 不能设置自定义请求头；ticket 方案避免把长期 access
 * token 放进 URL，也避免它进入代理/访问日志。ticket 消费后立即删除，不能重放。</p>
 */
@Component
@ConditionalOnProperty(name = "peergrab.ws.enabled", havingValue = "true", matchIfMissing = true)
public class WsAuthHandshakeInterceptor implements HandshakeInterceptor {

    private final AuthSessionService authTokens;
    private final UserQueryService directory;
    private final WsTicketService tickets;
    private final boolean allowQueryToken;

    @org.springframework.beans.factory.annotation.Autowired
    public WsAuthHandshakeInterceptor(AuthSessionService authTokens,
                                      UserQueryService directory,
                                      WsTicketService tickets,
                                      @Value("${peergrab.auth.ws-ticket.allow-query-token:false}")
                                      boolean allowQueryToken) {
        this.authTokens = authTokens;
        this.directory = directory;
        this.tickets = tickets;
        this.allowQueryToken = allowQueryToken;
    }

    /** 单测便捷构造：只用旧 token 参数，不消费 ticket。 */
    WsAuthHandshakeInterceptor(AuthSessionService authTokens) {
        this(authTokens, null, null, true);
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (!(request instanceof ServletServerHttpRequest servletRequest)) return false;
        String ticketValue = servletRequest.getServletRequest().getParameter("ticket");
        Optional<WsTicketService.Ticket> ticket = tickets == null
                ? Optional.empty() : tickets.consume(ticketValue);
        String accessToken;
        long userId;
        if (ticket.isPresent()) {
            accessToken = ticket.get().accessToken();
            userId = ticket.get().userId();
        } else if (allowQueryToken) {
            accessToken = servletRequest.getServletRequest().getParameter("token");
            Optional<Long> resolved = authTokens.resolve(accessToken);
            if (resolved.isEmpty()) return false;
            userId = resolved.get();
        } else {
            return false;
        }

        Optional<Long> verified = authTokens.resolve(accessToken);
        if (verified.isEmpty() || verified.get() != userId) return false;
        if (directory != null && directory.findById(userId)
                .map(profile -> !profile.active()).orElse(false)) {
            return false;
        }
        attributes.put(WsHandler.ATTR_USER_ID, userId);
        attributes.put(WsHandler.ATTR_TOKEN, accessToken);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
