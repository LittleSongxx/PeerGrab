package com.peergrab.core.repository.errand;

import java.util.Optional;

/**
 * A publisher-scoped, durable idempotency claim. The claim and the task/funds must
 * commit in one local transaction. A competing request waits on the unique key.
 */
public interface PublishRequestRepository {

    record Claim(String payloadHash, Long errandId, String quoteSnapshotJson) {
        public Claim(String payloadHash, Long errandId) {
            this(payloadHash, errandId, null);
        }
    }

    /** Non-locking lookup before quoting; the transaction must still claim and recheck. */
    Optional<Claim> find(long publisherId, String requestId);

    /** Insert if absent, then lock and return the latest claim in the caller's transaction. */
    Claim claimAndLock(long publisherId, String requestId, String payloadHash);

    /** Persist the task ID and original server quote atomically with the task and funds. */
    int complete(long publisherId, String requestId, long errandId, String quoteSnapshotJson);
}
