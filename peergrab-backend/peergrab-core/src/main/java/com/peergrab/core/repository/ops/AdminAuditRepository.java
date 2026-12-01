package com.peergrab.core.repository.ops;

import java.time.Instant;
import java.util.List;

/** 后台写操作审计端口：与业务动作绑定，记录谁在什么时候对什么对象做了什么。 */
public interface AdminAuditRepository {

    void record(long adminId, String action, String targetType, long targetId, String detailJson);

    List<Entry> recent(int limit);

    record Entry(long id, long adminId, String action, String targetType, long targetId,
                 String detailJson, Instant createdAt) {
    }
}
