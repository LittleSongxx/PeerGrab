package com.peergrab.core.model.identity;

/** 登录凭证。密码只保存 BCrypt 哈希，任何层都不保存明文。 */
public record Credential(long userId, String passwordHash) {
}
