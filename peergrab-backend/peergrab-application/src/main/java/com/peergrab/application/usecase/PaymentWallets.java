package com.peergrab.application.usecase;

import com.peergrab.domain.wallet.model.AccountType;
import com.peergrab.domain.wallet.model.WalletAccount;
import com.peergrab.domain.wallet.ports.WalletRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;

/** 支付/提现用例共用的账户解析与请求键工具。 */
final class PaymentWallets {

    private PaymentWallets() {
    }

    /** PLATFORM 虚拟运营户（V6 seed：owner_id=0，account id=1000）。 */
    static WalletAccount requirePlatform(WalletRepository wallets) {
        return wallets.findByOwner(AccountType.PLATFORM_OWNER_ID, AccountType.PLATFORM)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "PLATFORM 账户缺失：确认 V6__payments.sql 已执行（owner_id=0）"));
    }

    /** 用户账户按需幂等开通并回读；开通放事务外，避免 ODKU 的 X 锁破坏账户加锁顺序。 */
    static WalletAccount requireUser(WalletRepository wallets, long userId) {
        wallets.ensureUserAccount(userId);
        return wallets.findByOwner(userId, AccountType.USER)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND,
                        "USER 账户缺失 userId=" + userId));
    }

    /** 客户端幂等键归一化：空串视为未提供；长度上限与表列一致。 */
    static String normalizeRequestId(String requestId) {
        if (requestId == null) {
            return null;
        }
        String trimmed = requestId.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > 48) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "requestId 长度不能超过 48");
        }
        return trimmed;
    }

    static int clampPage(int page) {
        return Math.max(0, page);
    }

    static int clampSize(int size, int max) {
        return Math.min(Math.max(size, 1), max);
    }
}
