package com.peergrab.domain.identity.ports;

import com.peergrab.domain.identity.model.Credential;

import java.util.Optional;

/** 登录凭证端口：读取/写入 BCrypt 哈希。 */
public interface CredentialPort {

    Optional<Credential> find(long userId);

    void upsert(long userId, String passwordHash);
}
