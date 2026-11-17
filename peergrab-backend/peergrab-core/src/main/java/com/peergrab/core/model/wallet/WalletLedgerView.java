package com.peergrab.core.model.wallet;

import java.time.Instant;

public record WalletLedgerView(long id, Instant time, String direction, long amountCents,
                      String refType, long refId, String bizNo, String accountType) {}
