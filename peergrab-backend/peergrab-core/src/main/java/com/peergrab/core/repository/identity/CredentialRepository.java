package com.peergrab.core.repository.identity;

import com.peergrab.core.model.identity.Credential;

import java.util.Optional;

/** 登录凭证端口：读取/写入 BCrypt 哈希。 */
public interface CredentialRepository {

    Optional<Credential> find(long userId);

    void upsert(long userId, String passwordHash);
}
