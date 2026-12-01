package com.peergrab.web.auth;

import com.peergrab.core.model.identity.Role;

import com.peergrab.core.service.identity.AuthSessionService;
import com.peergrab.core.model.identity.UserProfile;
import com.peergrab.core.service.identity.UserQueryService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AuthInterceptorTest {

    @Test
    void records_bearer_resolution_without_changing_authentication_result() {
        AuthSessionService auth = mock(AuthSessionService.class);
        when(auth.resolve("good")).thenReturn(Optional.of(42L));
        when(auth.resolve("bad")).thenReturn(Optional.empty());

        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        AuthInterceptor interceptor = new AuthInterceptor(auth, false, meters);
        MockHttpServletRequest accepted = new MockHttpServletRequest();
        accepted.addHeader("Authorization", "Bearer good");
        assertTrue(interceptor.preHandle(accepted, new MockHttpServletResponse(), new Object()));
        assertEquals(42L, accepted.getAttribute(CurrentUser.ATTR));
        assertEquals(Set.of(com.peergrab.core.model.identity.Role.USER),
                accepted.getAttribute(CurrentUser.ATTR_ROLES));

        MockHttpServletRequest rejected = new MockHttpServletRequest();
        rejected.addHeader("Authorization", "Bearer bad");
        MockHttpServletResponse response = new MockHttpServletResponse();
        assertFalse(interceptor.preHandle(rejected, response, new Object()));
        assertEquals(401, response.getStatus());

        assertEquals(1, meters.get("peergrab.auth.resolve").tag("outcome", "accepted").timer().count());
        assertEquals(1, meters.get("peergrab.auth.resolve").tag("outcome", "rejected").timer().count());
        assertTrue(meters.getMeters().stream().flatMap(meter -> meter.getId().getTags().stream())
                .noneMatch(tag -> tag.getValue().contains("good") || tag.getValue().contains("bad")));
    }

    @Test
    void disabled_user_is_rejected_with_403() {
        AuthSessionService auth = mock(AuthSessionService.class);
        when(auth.resolve("disabled-token")).thenReturn(Optional.of(7L));
        UserQueryService directory = mock(UserQueryService.class);
        when(directory.findById(7L)).thenReturn(Optional.of(new UserProfile(
                7L, "disabled", "禁用用户", 1L, UserProfile.Status.DISABLED,
                BigDecimal.ZERO, 0, Instant.now())));

        AuthInterceptor interceptor = new AuthInterceptor(auth, directory, false, new SimpleMeterRegistry());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer disabled-token");
        MockHttpServletResponse response = new MockHttpServletResponse();

        assertFalse(interceptor.preHandle(request, response, new Object()));
        assertEquals(403, response.getStatus());
    }

    @Test
    void roles_come_from_directory_for_token_identity() {
        AuthSessionService auth = mock(AuthSessionService.class);
        when(auth.resolve("admin-token")).thenReturn(Optional.of(9002L));
        UserQueryService directory = mock(UserQueryService.class);
        when(directory.findById(9002L)).thenReturn(Optional.of(new UserProfile(
                9002L, "admin9002", "管理员", 1L, UserProfile.Status.ACTIVE,
                BigDecimal.ZERO, 0, Instant.now())));
        when(directory.rolesOf(9002L)).thenReturn(
                Set.of(com.peergrab.core.model.identity.Role.ADMIN));

        AuthInterceptor interceptor = new AuthInterceptor(auth, directory, false, new SimpleMeterRegistry());
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer admin-token");
        assertTrue(interceptor.preHandle(request, new MockHttpServletResponse(), new Object()));
        assertEquals(Set.of(com.peergrab.core.model.identity.Role.ADMIN),
                request.getAttribute(CurrentUser.ATTR_ROLES));
    }
}
