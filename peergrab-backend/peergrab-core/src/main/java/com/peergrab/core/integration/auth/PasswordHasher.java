package com.peergrab.core.integration.auth;

/** 密码哈希接口：业务服务通过此接口进行哈希与校验，具体算法由实现封装。 */
public interface PasswordHasher {

    String hash(String rawPassword);

    boolean matches(String rawPassword, String passwordHash);
}
