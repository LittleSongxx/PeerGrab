package com.peergrab.core.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

import com.peergrab.core.integration.auth.PasswordHasher;

/**
 * 身份组件装配：通过 PasswordHasher 接口封装 BCrypt，
 * 业务服务不依赖具体哈希算法。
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
