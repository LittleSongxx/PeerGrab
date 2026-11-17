package com.peergrab.domain.payment.model;

import com.peergrab.domain.wallet.model.LedgerEntry;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;

import java.time.Instant;

/**
 * 钱包冻结记录：一次提现申请对应一条 HELD，审核后进入 RELEASED / REFUNDED。
 *
 * <p>冻结只改 {@code wallet_account.available/frozen}，不写 {@code wallet_ledger}
 * （账户总额不变）；放款时才写一借一贷两腿流水。对账据此校验
 * "frozen == sum(HELD holds)"，见 {@code ReconRepository#findHoldDiffs()}。</p>
 */
public record WalletHold(long id, String bizNo, long userId, Money amount, Status status,
                         LedgerEntry.RefType refType, long refId,
                         Instant createdAt, Instant releasedAt) {

    public enum Status { HELD, RELEASED, REFUNDED }

    public WalletHold {
        if (amount == null || amount.cents() <= 0) {
            throw new IllegalArgumentException("冻结金额必须为正");
        }
        if (status == Status.RELEASED && refType != LedgerEntry.RefType.WITHDRAW) {
            throw new IllegalArgumentException("只有提现放款才会 RELEASED");
        }
    }

    public static WalletHold held(long id, String bizNo, long userId, Money amount,
                                  LedgerEntry.RefType refType, long refId, Instant createdAt) {
        return new WalletHold(id, bizNo, userId, amount, Status.HELD, refType, refId, createdAt, null);
    }

    /** 审核通过放款：冻结资金转出到平台户。 */
    public WalletHold release(Instant at) {
        requireHeld();
        return new WalletHold(id, bizNo, userId, amount, Status.RELEASED, refType, refId, createdAt, at);
    }

    /** 审核拒绝 / 超时取消：冻结资金退回可用余额。 */
    public WalletHold refund(Instant at) {
        requireHeld();
        return new WalletHold(id, bizNo, userId, amount, Status.REFUNDED, refType, refId, createdAt, at);
    }

    public boolean held() {
        return status == Status.HELD;
    }

    private void requireHeld() {
        if (status != Status.HELD) {
            throw new BizException(ErrorCode.HOLD_NOT_FOUND, "冻结记录不是 HELD 状态: " + status);
        }
    }
}
