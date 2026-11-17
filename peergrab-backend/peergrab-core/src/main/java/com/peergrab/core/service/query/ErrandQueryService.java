package com.peergrab.core.service.query;

import com.peergrab.core.model.errand.ErrandStatusChange;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.repository.errand.ErrandQueryRepository;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * 任务广场列表查询。
 *
 * 通过查询 Repository 读取列表和时间线，交易状态变更由对应业务 Service 处理。
 * 默认只查 PUBLISHED：广场展示的是"可抢的任务"，其他状态的任务属于
 * "我的任务"视角，混在一起展示会让跑腿看到一堆无法操作的任务。
 */
@Service
public class ErrandQueryService {

    private final ErrandQueryRepository queryRepository;
    private final ErrandRepository errandRepository;

    public ErrandQueryService(ErrandQueryRepository queryRepository, ErrandRepository errandRepository) {
        this.queryRepository = queryRepository;
        this.errandRepository = errandRepository;
    }

    public List<Errand> list(long campusId, String status, int page, int size) {
        String normalized = status == null || status.isBlank()
                ? ErrandStatus.PUBLISHED.name()
                : ErrandStatus.valueOf(status.toUpperCase()).name();
        // 深 offset 会放大排序成本：与钱包游标一样限制到有界页深。
        int boundedPage = Math.min(Math.max(page, 0), 1000);
        return queryRepository.list(campusId, normalized, boundedPage, Math.min(Math.max(size, 1), 50));
    }

    public CursorPage<Errand> listByCursor(long campusId, String status, String cursor, int size) {
        String normalized = status == null || status.isBlank()
                ? ErrandStatus.PUBLISHED.name()
                : ErrandStatus.valueOf(status.toUpperCase()).name();
        int normalizedSize = Math.min(Math.max(size, 1), 50);
        Cursor parsed = decode(cursor);
        List<ErrandQueryRepository.CursorItem> rows = queryRepository.listByCursor(
                campusId, normalized, parsed.createdAt(), parsed.id(), normalizedSize + 1);
        boolean hasNext = rows.size() > normalizedSize;
        List<ErrandQueryRepository.CursorItem> pageRows = hasNext ? rows.subList(0, normalizedSize) : rows;
        String nextCursor = null;
        if (hasNext && !pageRows.isEmpty()) {
            var last = pageRows.get(pageRows.size() - 1);
            nextCursor = encode(last.createdAt(), last.errand().id());
        }
        return new CursorPage<>(pageRows.stream().map(ErrandQueryRepository.CursorItem::errand).toList(), nextCursor);
    }

    public List<Errand> myPublished(long publisherId, int page, int size) {
        return queryRepository.listByPublisher(publisherId, Math.max(page, 0), Math.min(Math.max(size, 1), 50));
    }

    public List<Errand> myGrabbed(long runnerId, int page, int size) {
        return queryRepository.listByRunner(runnerId, Math.max(page, 0), Math.min(Math.max(size, 1), 50));
    }

    public List<ErrandStatusChange> statusLog(long errandId) {
        Errand errand = errandRepository.findById(errandId)
                .orElseThrow(() -> new BizException(ErrorCode.ERRAND_NOT_FOUND, "id=" + errandId));
        return queryRepository.statusLog(errand.campusId(), errandId);
    }

    private Cursor decode(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return new Cursor(null, null);
        }
        if (cursor.length() > 128) {
            throw new IllegalArgumentException("非法游标");
        }
        String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        String[] parts = raw.split(":", 2);
        if (parts.length != 2) {
            throw new IllegalArgumentException("非法游标");
        }
        return new Cursor(Instant.ofEpochMilli(Long.parseLong(parts[0])), Long.parseLong(parts[1]));
    }

    private String encode(Instant createdAt, long id) {
        String raw = createdAt.toEpochMilli() + ":" + id;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private record Cursor(Instant createdAt, Long id) {}
}
