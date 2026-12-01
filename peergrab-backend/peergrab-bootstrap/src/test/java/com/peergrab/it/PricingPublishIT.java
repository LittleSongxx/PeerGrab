package com.peergrab.it;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 校区楼栋/距离计价集成测试（Phase 5）：
 * 楼栋下拉 → 服务端报价 → 带楼栋发布时以服务端报价作为托管金额（忽略客户端 rewardCents）；
 * legacy（不带楼栋）发布继续使用客户端 rewardCents。
 *
 * <p>V5 种子：campus=1 六个楼栋 + 四条计费规则（DELIVERY base=200/perKm=100/perFloor=50）。
 * 图书馆(45.75,126.68) → 1号教学楼(45.7512,126.6815) 约 177m，计费 1 公里。
 * 发布走真实 HTTP（Bearer token），DB 断言覆盖 errand 快照、托管单、每单托管户与发单人钱包扣款。</p>
 *
 * <p>共享 DB 约束：只清理本用例创建的任务相关行（errand/escrow/每单账户/状态日志/幂等登记/Redis slot），
 * 不 truncate；发单人钱包与资金流水保留（与扣款一致，避免制造对账差异）。</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "peergrab.pricing.cache-ttl-seconds=0")
@org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "peergrab.it", matches = "true")
class PricingPublishIT {

    private static final long PUBLISHER = 1001L;
    private static final long CAMPUS = 1L;
    private static final long PICKUP = 5101L;
    private static final long DELIVERY = 5102L;

    @Autowired
    TestRestTemplate rest;
    @Autowired
    JdbcTemplate jdbc;
    @Autowired
    StringRedisTemplate redis;

    private String token;
    private final List<Long> createdErrands = new ArrayList<>();

    @BeforeAll
    static void requireMiddleware() {
        MiddlewareAvailable.require();
    }

    @BeforeEach
    void setUp() {
        token = login(PUBLISHER);
        createdErrands.clear();
    }

    @AfterEach
    void tearDown() {
        for (Long errandId : createdErrands) {
            // Redis 名额/布隆之外的抢单快照：发布只建 slot，这里顺带清 grabbed/pending。
            redis.delete(List.of("errand:slot:{" + errandId + "}",
                    "errand:grabbed:{" + errandId + "}", "errand:pending:{" + errandId + "}"));
            jdbc.update("DELETE FROM publish_request WHERE errand_id = ?", errandId);
            jdbc.update("DELETE FROM errand_status_log WHERE errand_id = ?", errandId);
            jdbc.update("DELETE FROM escrow_order WHERE errand_id = ?", errandId);
            jdbc.update("DELETE FROM wallet_account WHERE owner_id = ? AND owner_type IN ('ESCROW','COMMISSION')",
                    errandId);
            jdbc.update("DELETE FROM errand WHERE id = ?", errandId);
        }
        createdErrands.clear();
    }

    // ------------------------------------------------------------------ tests

    @Test
    @DisplayName("楼栋下拉返回 6 个种子楼栋；quote 返回完整费用分解且费用=三段之和")
    void buildings_and_quote_breakdown() {
        List<Map<String, Object>> buildings = buildings();
        assertTrue(buildings.size() >= 6, "campus 1 至少 6 个楼栋: " + buildings.size());
        Map<Long, String> names = new LinkedHashMap<>();
        for (Map<String, Object> building : buildings) {
            names.put(Long.parseLong(String.valueOf(building.get("id"))),
                    String.valueOf(building.get("name")));
        }
        for (long seedId = 5101L; seedId <= 5106L; seedId++) {
            assertTrue(names.containsKey(seedId), "缺少种子楼栋 " + seedId);
        }
        assertEquals("图书馆", names.get(PICKUP));
        assertEquals("1号教学楼", names.get(DELIVERY));

        Map<String, Object> groundFloor = quote(1);
        assertBetween(groundFloor, "distanceMeters", 165, 190);
        assertEquals(1, number(groundFloor, "billableKm"), "177m 应向上取整为 1 公里");
        assertEquals(200, number(groundFloor, "baseFeeCents"));
        assertEquals(100, number(groundFloor, "distanceFeeCents"));
        assertEquals(0, number(groundFloor, "floorFeeCents"), "1 层不计楼层费");
        assertEquals(300, number(groundFloor, "feeCents"));
        assertEquals(5201, number(groundFloor, "pricingRuleId"));
        assertEquals("DELIVERY", groundFloor.get("errandType"));
        assertEquals("5101", String.valueOf(
                ((Map<?, ?>) groundFloor.get("pickupBuilding")).get("id")));
        assertEquals("5102", String.valueOf(
                ((Map<?, ?>) groundFloor.get("deliveryBuilding")).get("id")));

        Map<String, Object> secondFloor = quote(2);
        assertEquals(50, number(secondFloor, "floorFeeCents"), "(2-1)*50");
        assertEquals(350, number(secondFloor, "feeCents"), "200+100+50");
        assertEquals(17, number(secondFloor, "commissionCents"), "350 × 5% 应向下取整为 17 分");
        assertEquals(number(secondFloor, "feeCents"),
                number(secondFloor, "baseFeeCents")
                        + number(secondFloor, "distanceFeeCents")
                        + number(secondFloor, "floorFeeCents"),
                "报价必须等于三段费用之和（未触发 clamp）");
        assertEquals(Boolean.FALSE, secondFloor.get("clampedToMin"));
        assertEquals(Boolean.FALSE, secondFloor.get("clampedToMax"));
    }

    @Test
    @DisplayName("带楼栋发布：托管金额=服务端报价，客户端 rewardCents 被忽略，位置/报价快照落库")
    void publish_with_buildings_uses_server_quote_as_escrow() {
        long walletBefore = walletAvailable(PUBLISHER);

        Map<String, Object> data = publish(Map.of(
                "campusId", CAMPUS,
                "type", "DELIVERY",
                "title", "pricing_it_quote_" + UUID.randomUUID().toString().substring(0, 8),
                "rewardCents", 9_999,          // 必须被忽略
                "slotTotal", 1,
                "pickupBuildingId", PICKUP,
                "deliveryBuildingId", DELIVERY,
                "pickupFloor", 1,
                "deliveryFloor", 2));
        long errandId = Long.parseLong(String.valueOf(data.get("errandId")));
        createdErrands.add(errandId);

        // 发布响应：冻结金额与报价一致
        assertEquals(350, number(data, "frozenCents"), "托管金额应为服务端报价 350 而不是客户端 9999");
        Map<?, ?> quote = (Map<?, ?>) data.get("quote");
        assertNotNull(quote, "带楼栋发布应返回 quote");
        assertEquals(350, parseNumber(quote.get("feeCents")));
        assertEquals(17, parseNumber(quote.get("commissionCents")), "发布报价沿用结算的向下取整");
        assertEquals(5201, parseNumber(quote.get("pricingRuleId")));

        Map<String, Object> detail = data(rest.exchange("/api/errands/" + errandId, HttpMethod.GET,
                new HttpEntity<>(bearerHeaders()), Map.class));
        Map<?, ?> detailQuote = (Map<?, ?>) detail.get("quote");
        assertNotNull(detailQuote);
        assertEquals(17, parseNumber(detailQuote.get("commissionCents")), "详情佣金应与报价一致");

        // errand 快照
        Map<String, Object> errand = jdbc.queryForMap("""
                SELECT reward_amount, quoted_fee_cents, distance_meters, pricing_rule_id,
                       pickup_building_id, delivery_building_id, pickup_floor, delivery_floor
                  FROM errand WHERE id = ?
                """, errandId);
        assertEquals(350, number(errand, "reward_amount"), "任务悬赏=服务端报价");
        assertEquals(350, number(errand, "quoted_fee_cents"));
        assertBetween(errand, "distance_meters", 165, 190);
        assertEquals(5201, number(errand, "pricing_rule_id"));
        assertEquals(PICKUP, number(errand, "pickup_building_id"));
        assertEquals(DELIVERY, number(errand, "delivery_building_id"));
        assertEquals(1, number(errand, "pickup_floor"));
        assertEquals(2, number(errand, "delivery_floor"));

        // 托管单与每单托管户
        Map<String, Object> escrow = jdbc.queryForMap(
                "SELECT amount, status FROM escrow_order WHERE errand_id = ?", errandId);
        assertEquals(350, number(escrow, "amount"), "托管单金额=服务端报价");
        assertEquals("HELD", escrow.get("status"));
        Map<String, Object> escrowAccount = jdbc.queryForMap("""
                SELECT available FROM wallet_account WHERE owner_id = ? AND owner_type = 'ESCROW'
                """, errandId);
        assertEquals(350, number(escrowAccount, "available"));

        // 钱包扣款=报价，而不是客户端金额
        assertEquals(walletBefore - 350, walletAvailable(PUBLISHER),
                "发单人钱包应只扣服务端报价 350");
    }

    @Test
    @DisplayName("legacy 发布（无楼栋）继续使用客户端 rewardCents，不写位置/报价快照")
    void legacy_publish_keeps_client_reward() {
        long walletBefore = walletAvailable(PUBLISHER);

        Map<String, Object> data = publish(Map.of(
                "campusId", CAMPUS,
                "type", "BUY",
                "title", "pricing_it_legacy_" + UUID.randomUUID().toString().substring(0, 8),
                "rewardCents", 777,
                "slotTotal", 1));
        long errandId = Long.parseLong(String.valueOf(data.get("errandId")));
        createdErrands.add(errandId);

        assertEquals(777, number(data, "frozenCents"));
        assertNull(data.get("quote"), "legacy 发布不应返回报价");

        Map<String, Object> errand = jdbc.queryForMap("""
                SELECT reward_amount, quoted_fee_cents, distance_meters, pricing_rule_id,
                       pickup_building_id, delivery_building_id
                  FROM errand WHERE id = ?
                """, errandId);
        assertEquals(777, number(errand, "reward_amount"));
        assertNull(errand.get("quoted_fee_cents"));
        assertNull(errand.get("distance_meters"));
        assertNull(errand.get("pricing_rule_id"));
        assertNull(errand.get("pickup_building_id"));
        assertNull(errand.get("delivery_building_id"));

        Map<String, Object> escrow = jdbc.queryForMap(
                "SELECT amount FROM escrow_order WHERE errand_id = ?", errandId);
        assertEquals(777, number(escrow, "amount"));
        assertEquals(walletBefore - 777, walletAvailable(PUBLISHER));
    }

    @Test
    @DisplayName("楼栋只给一半：发布返回 QUOTE_REQUIRED，不创建任务/不扣款")
    void partial_location_requires_quote() {
        long walletBefore = walletAvailable(PUBLISHER);
        HttpHeaders headers = jsonHeaders();
        headers.set("X-Request-Id", UUID.randomUUID().toString());
        var response = rest.exchange("/api/errands", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "campusId", CAMPUS,
                        "type", "DELIVERY",
                        "title", "pricing_it_partial",
                        "rewardCents", 500,
                        "slotTotal", 1,
                        "pickupBuildingId", PICKUP,
                        "pickupFloor", 1), headers), Map.class);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("QUOTE_REQUIRED", response.getBody().get("code"),
                "半套位置应要求服务端报价: " + response.getBody());
        assertEquals(walletBefore, walletAvailable(PUBLISHER), "失败发布不应扣款");
    }

    @Test
    @DisplayName("发布重试保留完整报价，规则/楼栋停用不影响；取消后返回当前状态且不重复扣款")
    void retriesKeepTheOriginalHttpQuoteAndCanImmediatelyReadThePublishedTask() {
        String key = UUID.randomUUID().toString();
        Map<String, Object> body = Map.of("campusId", CAMPUS, "type", "DELIVERY",
                "title", "pricing_it_replay_" + key.substring(0, 8), "rewardCents", 9999,
                "slotTotal", 1, "pickupBuildingId", PICKUP, "deliveryBuildingId", DELIVERY,
                "pickupFloor", 1, "deliveryFloor", 2);
        long before = walletAvailable(PUBLISHER);
        long originalBase = jdbc.queryForObject("SELECT base_fee_cents FROM pricing_rule WHERE id=5201", Long.class);
        Map<String, Object> first = publish(body, key);
        long id = Long.parseLong(String.valueOf(first.get("errandId")));
        createdErrands.add(id);
        try {
            jdbc.update("UPDATE pricing_rule SET base_fee_cents=base_fee_cents+500,active=0 WHERE id=5201");
            jdbc.update("UPDATE campus_building SET active=0 WHERE id=?", PICKUP);
            Map<String, Object> replay = publish(body, key);
            assertEquals(first, replay, "历史报价与楼栋信息必须完整重放");
            assertEquals(before - 350, walletAvailable(PUBLISHER));

            var detail = rest.exchange("/api/errands/" + id, HttpMethod.GET,
                    new HttpEntity<>(bearerHeaders()), Map.class);
            assertEquals(350, number(data(detail), "quotedFeeCents"), "返回发布成功后必须立即可查");

            var cancelled = rest.exchange("/api/errands/" + id + "/cancel", HttpMethod.POST,
                    new HttpEntity<>(Map.of(), jsonHeaders()), Map.class);
            assertEquals("OK", cancelled.getBody().get("code"));
            Map<String, Object> afterCancel = publish(body, key);
            assertEquals("CANCELLED", afterCancel.get("status"));
            assertEquals(first.get("quote"), afterCancel.get("quote"));
            assertEquals(before, walletAvailable(PUBLISHER), "重试不得再次托管已取消任务");
        } finally {
            jdbc.update("UPDATE pricing_rule SET base_fee_cents=?,active=1 WHERE id=5201", originalBase);
            jdbc.update("UPDATE campus_building SET active=1 WHERE id=?", PICKUP);
        }
    }

    // ---------------------------------------------------------------- helpers

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> buildings() {
        var response = rest.exchange("/api/campus/" + CAMPUS + "/buildings",
                HttpMethod.GET, new HttpEntity<>(bearerHeaders()), Map.class);
        assertNotNull(response.getBody());
        assertEquals("OK", response.getBody().get("code"), "楼栋接口失败: " + response.getBody());
        return (List<Map<String, Object>>) response.getBody().get("data");
    }

    private Map<String, Object> quote(int deliveryFloor) {
        var response = rest.exchange("/api/errands/quote", HttpMethod.POST,
                new HttpEntity<>(Map.of(
                        "campusId", CAMPUS,
                        "type", "DELIVERY",
                        "pickupBuildingId", PICKUP,
                        "deliveryBuildingId", DELIVERY,
                        "pickupFloor", 1,
                        "deliveryFloor", deliveryFloor), jsonHeaders()), Map.class);
        return data(response);
    }

    private Map<String, Object> publish(Map<String, Object> body) {
        return publish(body, UUID.randomUUID().toString());
    }

    private Map<String, Object> publish(Map<String, Object> body, String requestId) {
        HttpHeaders headers = jsonHeaders();
        headers.set("X-Request-Id", requestId);
        var response = rest.exchange("/api/errands", HttpMethod.POST,
                new HttpEntity<>(body, headers), Map.class);
        assertEquals(200, response.getStatusCode().value());
        return data(response);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> data(org.springframework.http.ResponseEntity<Map> response) {
        assertNotNull(response.getBody());
        assertEquals("OK", response.getBody().get("code"), "响应应为 OK: " + response.getBody());
        return (Map<String, Object>) response.getBody().get("data");
    }

    private HttpHeaders bearerHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        return headers;
    }

    private HttpHeaders jsonHeaders() {
        HttpHeaders headers = bearerHeaders();
        headers.set("Content-Type", "application/json");
        return headers;
    }

    private String login(long userId) {
        var response = rest.postForEntity("/api/auth/login",
                Map.of("userId", userId, "password", passwordOf(userId)), Map.class);
        assertEquals(200, response.getStatusCode().value(), "登录失败: " + response.getBody());
        @SuppressWarnings("unchecked")
        Map<String, Object> data = (Map<String, Object>) response.getBody().get("data");
        String accessToken = (String) data.get("token");
        assertNotNull(accessToken, "登录响应缺少 token: " + response.getBody());
        return accessToken;
    }

    private static String passwordOf(long userId) {
        return switch ((int) userId) {
            case 1001 -> "integration-publisher-password";
            case 2001 -> "integration-runner-2001-password";
            case 2002 -> "integration-runner-2002-password";
            default -> throw new IllegalArgumentException("no demo password for " + userId);
        };
    }

    private long walletAvailable(long userId) {
        Long value = jdbc.queryForObject("""
                SELECT available FROM wallet_account WHERE owner_id = ? AND owner_type = 'USER'
                """, Long.class, userId);
        assertNotNull(value, "钱包账户不存在 userId=" + userId);
        return value;
    }

    private static int number(Map<String, Object> row, String key) {
        return (int) parseNumber(row.get(key));
    }

    private static long parseNumber(Object value) {
        assertNotNull(value, "数值字段不应为 null");
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(String.valueOf(value));
    }

    private static void assertBetween(Map<String, Object> row, String key, int min, int max) {
        int value = number(row, key);
        assertTrue(value >= min && value <= max,
                key + " 应在 [" + min + "," + max + "] 之间，实际=" + value);
    }
}
