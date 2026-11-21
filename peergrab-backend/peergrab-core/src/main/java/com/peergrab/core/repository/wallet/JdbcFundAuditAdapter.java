package com.peergrab.core.repository.wallet;

import com.peergrab.core.repository.wallet.FundAuditRepository;

import com.peergrab.shared.SnowflakeIdGenerator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 资金审计的 JDBC 实现：必须在资金事务内执行（MANDATORY）。
 *
 * 资金成功时审计必须一起提交；审计失败时资金事务回滚，避免“钱已结算、审计缺失”。
 * 同一 (biz_no, action) 使用唯一键和幂等 INSERT，重复结算重放不会重复审计。
 */
@Repository
public class JdbcFundAuditAdapter implements FundAuditRepository {

    private final JdbcTemplate jdbc;
    private final SnowflakeIdGenerator idGenerator;

    public JdbcFundAuditAdapter(JdbcTemplate jdbc, SnowflakeIdGenerator idGenerator) {
        this.jdbc = jdbc;
        this.idGenerator = idGenerator;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(String bizNo, String action, long errandId, long operatorId,
                       String detailJson, boolean success, String message) {
        jdbc.update("""
                INSERT INTO fund_audit_log (id, biz_no, action, errand_id, operator_id,
                                            detail, result, message)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON DUPLICATE KEY UPDATE id = id
                """,
                idGenerator.nextId(), bizNo, action, errandId, operatorId,
                detailJson, success ? "SUCCESS" : "FAILED",
                message == null ? null : message.substring(0, Math.min(message.length(), 250)));
    }
}
