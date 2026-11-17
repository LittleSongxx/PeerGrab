package com.peergrab.it;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/** Verify that the HTTP view uses the effective commission configuration, rather than a fixed 5%. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "peergrab.settle.commission-rate=0.29")
@EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class PricingCommissionRateIT {
    @Autowired TestRestTemplate rest;

    @BeforeAll
    static void middleware() {
        MiddlewareAvailable.require();
    }

    @Test
    void quoteUsesConfiguredCommissionAndFloorsFractionalCents() {
        var login = rest.postForEntity("/api/auth/login", Map.of(
                "userId", 1001, "password", "integration-publisher-password"), Map.class);
        assertEquals(200, login.getStatusCode().value());
        assertNotNull(login.getBody());
        assertEquals("OK", login.getBody().get("code"));
        Map<?, ?> session = (Map<?, ?>) login.getBody().get("data");
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth((String) session.get("token"));
        try {
            var response = rest.exchange("/api/errands/quote", HttpMethod.POST,
                    new HttpEntity<>(Map.of("campusId", 1, "type", "DELIVERY",
                            "pickupBuildingId", 5101, "deliveryBuildingId", 5102,
                            "pickupFloor", 1, "deliveryFloor", 2), headers), Map.class);
            assertEquals(200, response.getStatusCode().value());
            assertNotNull(response.getBody());
            assertEquals("OK", response.getBody().get("code"));
            Map<?, ?> quote = (Map<?, ?>) response.getBody().get("data");
            assertEquals("350", quote.get("feeCents"));
            assertEquals("101", quote.get("commissionCents"));
        } finally {
            rest.exchange("/api/auth/logout", HttpMethod.POST, new HttpEntity<>(headers), Map.class);
        }
    }
}
