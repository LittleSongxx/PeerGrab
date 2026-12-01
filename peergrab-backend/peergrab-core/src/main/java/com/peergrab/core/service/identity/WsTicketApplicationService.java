package com.peergrab.core.service.identity;

import com.peergrab.core.integration.auth.WsTicketService;
import org.springframework.stereotype.Service;

/** Controller 通过应用服务获取 WS ticket，避免 web 层直接依赖 integration。 */
@Service
public class WsTicketApplicationService {

    private final WsTicketService tickets;

    public WsTicketApplicationService(WsTicketService tickets) {
        this.tickets = tickets;
    }

    public String issue(long userId, String accessToken) {
        return tickets.issue(userId, accessToken);
    }

    public long ttlSeconds() {
        return tickets.ttlSeconds();
    }
}
