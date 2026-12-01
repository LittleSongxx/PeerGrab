package com.peergrab.core.service.trade;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.UUID;

final class PublishTestSupport {
    private PublishTestSupport() {}

    static PlatformTransactionManager transactions() {
        return new DataSourceTransactionManager(new DriverManagerDataSource(
                "jdbc:h2:mem:publish_" + UUID.randomUUID(), "sa", ""));
    }

    static PublishPhaseMetrics metrics() {
        return new PublishPhaseMetrics(new SimpleMeterRegistry());
    }
}
