package com.peergrab.domain.identity.ports;

import com.peergrab.domain.identity.model.StoredFile;

import java.util.Optional;

/**
 * 文件存储端口。元数据落库，文件本体由实现方决定存放介质。
 *
 * <p>实现方必须校验大小与内容类型，并计算 sha256；读取时由应用层做归属/角色鉴权。
 * 访问控制不放在端口里，端口只负责“存 / 读”。</p>
 */
public interface FileStoragePort {

    StoredFile store(long ownerId, StoredFile.Purpose purpose, String originalName,
                     String contentType, byte[] content);

    Optional<StoredFile> findMetadata(long id);

    byte[] read(StoredFile file);
}
