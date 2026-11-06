package com.peergrab.domain.identity.ports;

/** 密码哈希端口：domain/application 不认识 BCrypt 实现，只做“哈希 + 校验”。 */
public interface PasswordHasherPort {

    String hash(String rawPassword);

    boolean matches(String rawPassword, String passwordHash);
}
