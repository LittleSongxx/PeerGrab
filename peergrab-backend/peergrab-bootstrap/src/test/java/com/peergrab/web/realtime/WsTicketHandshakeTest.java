package com.peergrab.web.realtime;

import com.peergrab.core.integration.auth.WsTicketService;
import com.peergrab.core.service.identity.AuthSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.http.server.ServletServerHttpResponse;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.socket.WebSocketHandler;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WsTicketHandshakeTest {

    @Test
    void ticketIsConsumedOnceAndBindsAccessToken() {
        AuthSessionService auth = mock(AuthSessionService.class);
        WsTicketService tickets = mock(WsTicketService.class);
        when(tickets.consume("ticket-1"))
                .thenReturn(Optional.of(new WsTicketService.Ticket(42L, "access-1")), Optional.empty());
        when(auth.resolve("access-1")).thenReturn(Optional.of(42L));

        WsAuthHandshakeInterceptor interceptor = new WsAuthHandshakeInterceptor(auth, null, tickets, false);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setParameter("ticket", "ticket-1");
        Map<String, Object> attributes = new HashMap<>();

        assertTrue(interceptor.beforeHandshake(new ServletServerHttpRequest(request),
                new ServletServerHttpResponse(new MockHttpServletResponse()),
                mock(WebSocketHandler.class), attributes));
        assertEquals(42L, attributes.get(WsHandler.ATTR_USER_ID));
        assertEquals("access-1", attributes.get(WsHandler.ATTR_TOKEN));

        assertFalse(interceptor.beforeHandshake(new ServletServerHttpRequest(request),
                new ServletServerHttpResponse(new MockHttpServletResponse()),
                mock(WebSocketHandler.class), new HashMap<>()));
    }
}
