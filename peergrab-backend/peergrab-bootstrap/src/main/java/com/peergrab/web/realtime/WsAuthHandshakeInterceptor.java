package com.peergrab.web.realtime;

import com.peergrab.core.service.identity.AuthSessionService;
import com.peergrab.core.service.identity.UserQueryService;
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
 * WebSocket 握手鉴权：从 ?token=xxx 解析用户身份。
 *
 * 为什么用 query 参数而不是 header：浏览器原生 WebSocket API
 * 不能设置自定义请求头，query 是标准做法。token 会出现在 URL 里，
 * 生产环境应上 WSS + 短时效一次性 ticket，教程里讲这个演进。
 */
@Component
@ConditionalOnProperty(name = "peergrab.ws.enabled", havingValue = "true", matchIfMissing = true)
public class WsAuthHandshakeInterceptor implements HandshakeInterceptor {

    private final AuthSessionService authTokens;
    private final UserQueryService directory;

    @org.springframework.beans.factory.annotation.Autowired
    public WsAuthHandshakeInterceptor(AuthSessionService authTokens, UserQueryService directory) {
        this.authTokens = authTokens;
        this.directory = directory;
    }

    /** 单测便捷构造：不校验账号禁用状态。 */
    WsAuthHandshakeInterceptor(AuthSessionService authTokens) {
        this.authTokens = authTokens;
        this.directory = null;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (request instanceof ServletServerHttpRequest servletRequest) {
            String token = servletRequest.getServletRequest().getParameter("token");
            Optional<Long> userId = authTokens.resolve(token);
            if (userId.isPresent()) {
                if (directory != null && directory.findById(userId.get())
                        .map(profile -> !profile.active()).orElse(false)) {
                    return false; // 已禁用账号不允许建立长连接
                }
                attributes.put(WsHandler.ATTR_USER_ID, userId.get());
                attributes.put(WsHandler.ATTR_TOKEN, token);
                return true;
            }
        }
        return false; // 未认证：拒绝握手
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
