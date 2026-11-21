package com.peergrab.core.repository.wallet;

/**
 * 资金审计端口。实现必须在资金事务内执行（MANDATORY），审计失败随资金事务回滚：
 * 资金成功则审计必须落库；同一业务号+动作只保留一条。
 */
public interface FundAuditRepository {

    void record(String bizNo, String action, long errandId, long operatorId,
                String detailJson, boolean success, String message);
}
