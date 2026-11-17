package com.peergrab.web.config;

import com.peergrab.core.model.identity.Credential;
import com.peergrab.core.model.identity.Role;
import com.peergrab.core.repository.identity.CredentialRepository;
import com.peergrab.core.integration.auth.PasswordHasher;
import com.peergrab.core.repository.identity.UserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 演示身份初始化：把 peergrab.auth.demo.password-* 的明文口令写成 BCrypt 哈希。
 *
 * <p>Flyway V2 只负责插入 app_user / user_role 与认证状态；密码哈希不能在 SQL 里写死，
 * 所以由本 Bean 在启动时按配置写入 user_credential（已匹配则跳过，避免每次启动重新哈希）。</p>
 *
 * <p>安全约束：demo.enabled=true 时五个演示口令必须都存在、至少 8 字符且互不相同；
 * 任何一个缺失都直接让进程启动失败，而不是留下“无凭证的演示账号”。</p>
 */
@Component
public class DemoUserInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(DemoUserInitializer.class);

    private static final List<DemoAccount> DEMO_ACCOUNTS = List.of(
            new DemoAccount(1001L, Role.USER),
            new DemoAccount(2001L, Role.USER),
            new DemoAccount(2002L, Role.USER),
            new DemoAccount(9001L, Role.ARBITRATOR),
            new DemoAccount(9002L, Role.ADMIN));

    private final boolean enabled;
    private final Map<Long, String> passwords;
    private final CredentialRepository credentials;
    private final PasswordHasher hasher;
    private final UserRepository directory;

    public DemoUserInitializer(@Value("${peergrab.auth.demo.enabled:false}") boolean enabled,
                               @Value("${peergrab.auth.demo.password-1001:}") String password1001,
                               @Value("${peergrab.auth.demo.password-2001:}") String password2001,
                               @Value("${peergrab.auth.demo.password-2002:}") String password2002,
                               @Value("${peergrab.auth.demo.password-9001:}") String password9001,
                               @Value("${peergrab.auth.demo.password-9002:}") String password9002,
                               CredentialRepository credentials,
                               PasswordHasher hasher,
                               UserRepository directory) {
        this.enabled = enabled;
        this.credentials = credentials;
        this.hasher = hasher;
        this.directory = directory;
        Map<Long, String> configured = new LinkedHashMap<>();
        configured.put(1001L, password1001);
        configured.put(2001L, password2001);
        configured.put(2002L, password2002);
        configured.put(9001L, password9001);
        configured.put(9002L, password9002);
        this.passwords = Map.copyOf(configured);
        if (enabled) {
            validate(configured);
        }
    }

    private static void validate(Map<Long, String> configured) {
        Set<String> distinct = new HashSet<>();
        List<String> problems = new ArrayList<>();
        for (Map.Entry<Long, String> entry : configured.entrySet()) {
            String password = entry.getValue();
            if (password == null || password.isBlank()) {
                problems.add(entry.getKey() + " 未配置口令");
                continue;
            }
            if (password.length() < 8) {
                problems.add(entry.getKey() + " 口令少于 8 字符");
            }
            if (!distinct.add(password)) {
                problems.add(entry.getKey() + " 口令与其他演示身份重复");
            }
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException(
                    "演示登录启用时，五个演示身份须各配置不同的至少 8 字符口令: " + problems);
        }
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        int written = 0;
        for (DemoAccount account : DEMO_ACCOUNTS) {
            if (!directory.exists(account.userId())) {
                throw new IllegalStateException(
                        "演示身份 " + account.userId() + " 不存在：请确认 Flyway V2 已执行（app_user 种子）");
            }
            Set<Role> roles = directory.rolesOf(account.userId());
            if (!roles.contains(account.role())) {
                throw new IllegalStateException("演示身份 " + account.userId() + " 缺少角色 "
                        + account.role() + "，实际角色=" + roles);
            }
            String password = passwords.get(account.userId());
            Optional<Credential> existing = credentials.find(account.userId());
            if (existing.isPresent() && hasher.matches(password, existing.get().passwordHash())) {
                continue;
            }
            credentials.upsert(account.userId(), hasher.hash(password));
            written++;
        }
        log.warn("演示登录已启用：已写入/刷新 {} 个演示身份的 BCrypt 口令哈希。"
                + "该功能仅用于公开演示；真实业务部署必须关闭 PEERGRAB_AUTH_DEMO_ENABLED。", written);
    }

    private record DemoAccount(long userId, Role role) {
    }
}
