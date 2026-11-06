package com.peergrab.domain.dispute.model;

import java.time.Instant;

/**
 * 争议证据。文本与文件二选一或同时提交：
 * fileId 指向 stored_file（purpose 必须是 DISPUTE_EVIDENCE），content 是补充说明。
 *
 * <p>side 由上传者在任务中的身份决定，不接受客户端传值：
 * 发单人提交即 PUBLISHER，当前跑腿提交即 RUNNER。</p>
 */
public record DisputeEvidence(
        long id,
        long disputeId,
        long uploaderId,
        Side side,
        Long fileId,
        String content,
        Instant createdAt) {

    public enum Side {
        PUBLISHER,
        RUNNER
    }
}
