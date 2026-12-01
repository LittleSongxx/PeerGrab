-- Coordination uses database time. Expired owners can be reclaimed after a crash.
CREATE TABLE worker_job_lock (
    name VARCHAR(64) NOT NULL PRIMARY KEY,
    lock_until TIMESTAMP(3) NOT NULL,
    locked_at TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    locked_by VARCHAR(255) NOT NULL
) ENGINE=InnoDB;

-- One mutex serializes startup registration and contract checks across processes.
CREATE TABLE runtime_contract_mutex (
    id TINYINT NOT NULL PRIMARY KEY
) ENGINE=InnoDB;
INSERT INTO runtime_contract_mutex (id) VALUES (1);

CREATE TABLE runtime_contract_member (
    instance_id VARCHAR(64) NOT NULL PRIMARY KEY,
    process_name VARCHAR(64) NOT NULL,
    fingerprint CHAR(64) NOT NULL,
    expires_at TIMESTAMP(3) NOT NULL,
    INDEX idx_runtime_contract_expiry (expires_at)
) ENGINE=InnoDB;
