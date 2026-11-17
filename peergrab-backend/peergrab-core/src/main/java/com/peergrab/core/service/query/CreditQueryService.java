package com.peergrab.core.service.query;

import com.peergrab.core.model.credit.CreditRankingEntry;

import com.peergrab.core.model.credit.CreditEvent;
import com.peergrab.core.model.credit.CreditEventType;
import com.peergrab.core.integration.ranking.CreditRankingStore;
import com.peergrab.core.repository.credit.CreditRepository;
import org.springframework.stereotype.Service;

import java.util.List;

/** 信用分查询：我的分数与事件流水、校区排行榜 */
@Service
public class CreditQueryService {

    private final CreditRepository creditRepository;
    private final CreditRankingStore rankingStore;

    public CreditQueryService(CreditRepository creditRepository, CreditRankingStore rankingStore) {
        this.creditRepository = creditRepository;
        this.rankingStore = rankingStore;
    }

    public int myScore(long userId) {
        return creditRepository.scoreOf(userId);
    }

    public List<CreditEvent> myEvents(long userId) {
        return creditRepository.recentEvents(userId, CreditEventType.WINDOW_DAYS, 50);
    }

    public List<CreditRankingEntry> ranking(long campusId, int limit) {
        return rankingStore.top(campusId, Math.min(Math.max(limit, 1), 100));
    }
}
