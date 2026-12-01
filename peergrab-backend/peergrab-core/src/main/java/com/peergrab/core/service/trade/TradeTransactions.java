package com.peergrab.core.service.trade;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class TradeTransactions {
    private final TransactionOperations status;
    private final TransactionOperations funds;
    private final TransactionOperations batch;
    private final Timer statusTime;
    private final Timer fundsTime;
    private final Timer batchTime;

    @org.springframework.beans.factory.annotation.Autowired
    public TradeTransactions(PlatformTransactionManager manager, MeterRegistry metrics,
                             @Value("${peergrab.errand.status-transaction-timeout-seconds:5}") int statusSeconds,
                             @Value("${peergrab.trade.fund-transaction-timeout-seconds:10}") int fundSeconds,
                             @Value("${peergrab.settle.batch-transaction-timeout-seconds:30}") int batchSeconds) {
        this(template(manager, statusSeconds), template(manager, fundSeconds), template(manager, batchSeconds), metrics);
    }

    TradeTransactions(TransactionOperations status, TransactionOperations funds, TransactionOperations batch,
                      MeterRegistry metrics) {
        this.status = status;
        this.funds = funds;
        this.batch = batch;
        this.statusTime = metrics.timer("peergrab.trade.transaction", "kind", "status");
        this.fundsTime = metrics.timer("peergrab.trade.transaction", "kind", "fund");
        this.batchTime = metrics.timer("peergrab.trade.transaction", "kind", "batch-settle");
    }

    <T> T status(TransactionCallback<T> action) {
        return statusTime.record(() -> status.execute(action));
    }

    <T> T funds(TransactionCallback<T> action) {
        return fundsTime.record(() -> funds.execute(action));
    }

    <T> T batchSettle(TransactionCallback<T> action) {
        return batchTime.record(() -> batch.execute(action));
    }

    private static TransactionTemplate template(PlatformTransactionManager manager, int seconds) {
        TransactionTemplate template = new TransactionTemplate(manager);
        template.setTimeout(seconds);
        return template;
    }
}
