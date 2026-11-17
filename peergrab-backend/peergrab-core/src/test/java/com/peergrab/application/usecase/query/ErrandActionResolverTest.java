package com.peergrab.application.usecase.query;

import com.peergrab.domain.errand.model.ErrandStatus;
import com.peergrab.domain.identity.model.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ErrandActionResolverTest {

    private final ErrandActionResolver resolver = new ErrandActionResolver(9001L);

    @Test
    @DisplayName("仲裁员不获得抢单动作，避免成为交易当事人")
    void arbitratorNeverSeesGrab() {
        var resolved = resolver.resolve(ErrandStatus.PUBLISHED, 1001L, null, 9001L);
        assertEquals("ARBITRATOR", resolved.role());
        assertFalse(resolved.actions().contains("GRAB"));
    }

    @Test
    @DisplayName("普通跑腿仍可抢单，发单人不能抢自己的任务")
    void ordinaryRunnerSeesGrab() {
        assertTrue(resolver.resolve(ErrandStatus.PUBLISHED, 1001L, null, 2001L)
                .actions().contains("GRAB"));
        assertFalse(resolver.resolve(ErrandStatus.PUBLISHED, 1001L, null, 1001L)
                .actions().contains("GRAB"));
    }

    @Test
    @DisplayName("REVIEW 只出现在终态且只给交易当事人")
    void review_only_for_parties_on_terminal_states() {
        assertTrue(resolver.resolve(ErrandStatus.SETTLED, 1001L, 2001L, 1001L)
                .actions().contains("REVIEW"), "发单人在 SETTLED 可评价");
        assertTrue(resolver.resolve(ErrandStatus.SETTLED, 1001L, 2001L, 2001L)
                .actions().contains("REVIEW"), "抢中者在 SETTLED 可评价");
        assertTrue(resolver.resolve(ErrandStatus.REFUNDED, 1001L, null, 1001L)
                .actions().contains("REVIEW"), "发单人在 REFUNDED 可评价");
        assertFalse(resolver.resolve(ErrandStatus.SETTLED, 1001L, 2001L, 3001L)
                .actions().contains("REVIEW"), "旁观者不可评价");
        assertFalse(resolver.resolve(ErrandStatus.DELIVERED, 1001L, 2001L, 1001L)
                .actions().contains("REVIEW"), "非终态不可评价");
    }

    @Test
    @DisplayName("角色集合优先于固定仲裁员 id：ADMIN 不能抢单，ARBITRATOR 可仲裁")
    void role_set_drives_tradable_and_arbitrate() {
        Set<Role> admin = Set.of(Role.ADMIN);
        var adminView = resolver.resolve(ErrandStatus.PUBLISHED, 1001L, null, 9002L, admin);
        assertFalse(adminView.actions().contains("GRAB"));
        assertEquals("ADMIN", adminView.role());

        Set<Role> arbitrator = Set.of(Role.ARBITRATOR);
        var disputeView = resolver.resolve(ErrandStatus.DISPUTED, 1001L, 2001L, 9001L, arbitrator);
        assertTrue(disputeView.actions().contains("ARBITRATE"));

        var userView = resolver.resolve(ErrandStatus.PUBLISHED, 1001L, null, 2001L,
                Set.of(Role.USER));
        assertTrue(userView.actions().contains("GRAB"));
    }
}
