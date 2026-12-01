package com.peergrab.core.service.identity;

import com.peergrab.core.integration.auth.AuthTokenProvider;
import com.peergrab.core.integration.auth.RefreshTokenProvider;
import com.peergrab.core.model.identity.Role;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/** Session issuance, refresh and revocation shared by the HTTP authentication endpoints. */
@Service
public class AuthSessionService {
    private final AuthTokenProvider tokens;

    public AuthSessionService(AuthTokenProvider tokens) {
        this.tokens = tokens;
    }

    public Optional<Long> resolve(String accessToken) {
        return tokens.resolve(accessToken);
    }

    public Map<String, Object> issueTokens(LoginService.Authenticated authenticated) {
        long userId = authenticated.userId();
        Map<String, Object> data = new LinkedHashMap<>();
        if (tokens instanceof RefreshTokenProvider refresh) {
            var pair = refresh.loginWithRefresh(userId);
            data.put("token", pair.accessToken());
            data.put("accessToken", pair.accessToken());
            data.put("refreshToken", pair.refreshToken());
        } else {
            String token = tokens.login(userId);
            data.put("token", token);
            data.put("accessToken", token);
        }
        data.put("userId", userId);
        data.put("username", authenticated.actor().username());
        data.put("displayName", authenticated.actor().nickname());
        data.put("roles", authenticated.roles().stream().map(Role::name).sorted().toList());
        data.put("role", authenticated.legacyRole());
        return data;
    }

    public Optional<Map<String, Object>> refresh(String refreshToken) {
        if (!(tokens instanceof RefreshTokenProvider refresh)) return Optional.empty();
        return refresh.refresh(refreshToken).map(pair -> {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("token", pair.accessToken());
            data.put("accessToken", pair.accessToken());
            data.put("refreshToken", pair.refreshToken());
            data.put("userId", pair.userId());
            return data;
        });
    }

    public boolean logout(String accessToken, String refreshToken) {
        boolean validAccess = accessToken != null && tokens.resolve(accessToken).isPresent();
        boolean validRefresh = false;
        if (refreshToken != null && tokens instanceof RefreshTokenProvider refresh) {
            validRefresh = refresh.revokeRefresh(refreshToken);
        }
        if (!validAccess && !validRefresh) return false;
        if (validAccess) tokens.logout(accessToken);
        return true;
    }
}
