package com.peergrab.core.service.trade;

import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.payment.PaymentRepository;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 支付/提现用例共用的账户解析与请求键工具。 */
final class PaymentWallets {

    private static final Logger log = LoggerFactory.getLogger(PaymentWallets.class);
    private PaymentWallets() {
    }

    /** PLATFORM 虚拟运营户（V6 seed：owner_id=0，account id=1000）。 */
    static WalletAccount requirePlatform(WalletRepository wallets) {
        return wallets.findByOwner(AccountType.PLATFORM_OWNER_ID, AccountType.PLATFORM)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "PLATFORM 账户缺失：确认 V6__payments.sql 已执行（owner_id=0）"));
    }

    /** Only provision a missing account. Existing wallets do not need an extra write lock. */
    static WalletAccount requireUser(WalletRepository wallets, long userId) {
        return wallets.findByOwner(userId, AccountType.USER)
                .orElseGet(() -> wallets.ensureAccount(userId, AccountType.USER));
    }

    static String requireRequestId(long userId, long amountCents, String requestId) {
        String trimmed = requestId == null ? "" : requestId.trim();
        if (userId <= 0 || amountCents <= 0 || trimmed.isEmpty() || trimmed.length() > 48) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "支付需要有效金额及 1 至 48 字符的 requestId");
        }
        return trimmed;
    }

    static void requireSameRequest(long storedUser, long storedAmount, long userId, long amountCents) {
        if (storedUser != userId || storedAmount != amountCents) {
            throw new BizException(ErrorCode.REQUEST_CONFLICT, "请求键与原订单参数不匹配");
        }
    }

    static void requireOutsideTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("payment channel work requires a committed order");
        }
    }

    static void defer(PaymentRepository payments, PaymentRepository.Work work, long id, String token,
                      RuntimeException failure) {
        try {
            payments.retry(work, id, token);
        } catch (RuntimeException retryFailure) {
            failure.addSuppressed(retryFailure);
        }
        log.warn("支付待恢复 kind={} id={}", work, id, failure);
    }
}
