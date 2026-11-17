package com.peergrab.core.model.wallet;

import java.time.Instant;

/**
 * 钱包流水查询视图。
 * @param accountType 账户类型（USER/ESCROW/COMMISSION），用于区分用户与每单系统户流水。
 */
public record WalletLedgerView(long id, Instant time, String direction, long amountCents,
                      String refType, long refId, String bizNo, String accountType) {}
