package com.peergrab.core.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.peergrab.core.integration.auth.PasswordHasher;

/**
 * 身份基础设施装配：BCrypt 密码哈希。
 *
 * <p>application 层只认识 {@link PasswordHasher}，把 spring-security-crypto
 * 关在基础设施层，领域/用例不依赖具体哈希算法。</p>
 */
@Configuration
public class IdentityConfig {

    private static final int BCRYPT_STRENGTH = 10;

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(BCRYPT_STRENGTH);
    }

    @Bean
    public PasswordHasher passwordHasher(PasswordEncoder passwordEncoder) {
        return new PasswordHasher() {
            @Override
            public String hash(String rawPassword) {
                return passwordEncoder.encode(rawPassword);
            }

            @Override
            public boolean matches(String rawPassword, String passwordHash) {
                if (rawPassword == null || passwordHash == null || passwordHash.isBlank()) {
                    return false;
                }
                try {
                    return passwordEncoder.matches(rawPassword, passwordHash);
                } catch (IllegalArgumentException e) {
                    // 库里存了非 BCrypt 的历史哈希：按“密码不匹配”处理，不抛 500。
                    return false;
                }
            }
        };
    }
}
