package com.peergrab.web.auth;

import com.peergrab.core.service.identity.WsTicketApplicationService;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Result;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** 用 Bearer access token 换取短时、一次性的 WebSocket 握手 ticket。 */
@RestController
@RequestMapping("/api/auth")
public class WsTicketController {

    private final WsTicketApplicationService tickets;

    public WsTicketController(WsTicketApplicationService tickets) {
        this.tickets = tickets;
    }

    @PostMapping("/ws-ticket")
    public Result<Map<String, Object>> issue(
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return Result.fail(ErrorCode.UNAUTHORIZED);
        }
        String accessToken = authorization.substring(7).trim();
        return Result.ok(Map.of(
                "ticket", tickets.issue(CurrentUser.get(), accessToken),
                "expiresInSeconds", tickets.ttlSeconds()));
    }
}
