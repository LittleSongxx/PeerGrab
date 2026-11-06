package com.peergrab.domain.wallet.model;

/**
 * 账户类型。业务资金在 USER/ESCROW/COMMISSION 之间搬钱，三方金额之和恒定；
 * PLATFORM 是充值/提现的对手方虚拟运营户（真实部署应替换为持牌支付/存管账户）
 * 以及未来佣金归集户。
 */
public enum AccountType {
    /** 用户账户 */
    USER,
    /** 平台托管账户（系统户，存所有在途任务的悬赏金） */
    ESCROW,
    /** 平台佣金账户（系统户） */
    COMMISSION,
    /** 平台运营户（虚拟系统户，owner_id=0；充值资金来源/提现去向，V6 seed id=1000） */
    PLATFORM;

    /** PLATFORM 系统户的 owner_id，与 V6__payments.sql 的 seed 一致。 */
    public static final long PLATFORM_OWNER_ID = 0L;
}
