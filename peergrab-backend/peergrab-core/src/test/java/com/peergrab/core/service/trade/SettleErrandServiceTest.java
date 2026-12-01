package com.peergrab.core.service.trade;

import com.peergrab.shared.Result;

import com.peergrab.core.integration.ranking.CreditRankingStore;
import com.peergrab.core.repository.credit.CreditRepository;
import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.integration.realtime.RealtimeNotifier;
import com.peergrab.core.repository.wallet.FundAuditRepository;
import com.peergrab.core.repository.wallet.FundEventOutboxWriter;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

class SettleErrandServiceTest {

    @Test
    @DisplayName("自动结算消息早于数据库截止时间时返回 NOT_DUE，不触碰账务")
    void earlyAutoSettleMessageIsNotDue() {
        ErrandRepository errands = mock(ErrandRepository.class);
        WalletRepository wallets = mock(WalletRepository.class);
        Instant deadline = Instant.now().plusSeconds(3600);
        Errand delivered = Errand.rehydrate(7L, 1L, 1001L, ErrandType.DELIVERY, "测试",
                Money.ofCents(1000), 1, 2001L, ErrandStatus.DELIVERED, 1, 0, 3L,
                Instant.now().minusSeconds(60), Instant.now().minusSeconds(30), null, deadline, 0);
        when(errands.findById(7L)).thenReturn(Optional.of(delivered));

        var tx = mock(TransactionTemplate.class);
        var transactions = new TradeTransactions(tx, tx, tx, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
        SettleErrandService service = new SettleErrandService(
                errands, wallets, mock(FundAuditRepository.class), mock(FundEventOutboxWriter.class),
                new SnowflakeIdGenerator(1), mock(CacheEvictSupport.class),
                mock(CreditRepository.class), mock(CreditRankingStore.class),
                transactions, mock(RealtimeNotifier.class), 0.05);

        assertEquals(SettleErrandService.Result.NOT_DUE,
                service.settle(7L, Errand.SYSTEM_OPERATOR));
        verifyNoInteractions(wallets);
    }
}
