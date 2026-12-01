package com.peergrab.core.service.ops;

import com.peergrab.core.repository.wallet.JdbcFundEventOutboxRepository;
import org.springframework.stereotype.Service;

import java.util.List;

/** 资金 Outbox 死信的查询/重放应用服务；Controller 不直接依赖仓储。 */
@Service
public class OutboxAdminService {

    private final JdbcFundEventOutboxRepository outbox;

    public OutboxAdminService(JdbcFundEventOutboxRepository outbox) {
        this.outbox = outbox;
    }

    public List<JdbcFundEventOutboxRepository.DeadEvent> dead(int limit) {
        return outbox.findDead(Math.min(Math.max(limit, 1), 100));
    }

    public long countDead() {
        return outbox.countDead();
    }

    public boolean replay(String bizNo) {
        return outbox.replayDead(bizNo);
    }
}
