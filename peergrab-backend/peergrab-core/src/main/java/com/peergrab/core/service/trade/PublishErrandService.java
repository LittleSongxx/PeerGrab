package com.peergrab.core.service.trade;

import com.peergrab.shared.Result;

import com.peergrab.core.model.errand.Errand;
import com.peergrab.core.model.errand.ErrandStatus;
import com.peergrab.core.model.errand.ErrandType;
import com.peergrab.core.integration.cache.ErrandCache;
import com.peergrab.core.repository.errand.ErrandRepository;
import com.peergrab.core.repository.errand.PublishRequestRepository;
import com.peergrab.core.integration.grab.GrabSlotStore;
import com.peergrab.core.model.wallet.AccountType;
import com.peergrab.core.model.wallet.EscrowOrder;
import com.peergrab.core.model.wallet.LedgerEntry;
import com.peergrab.core.model.wallet.WalletAccount;
import com.peergrab.core.repository.wallet.WalletRepository;
import com.peergrab.core.service.pricing.ErrandPricingService;
import com.peergrab.core.service.security.ActorRolePolicy;
import com.peergrab.shared.BizException;
import com.peergrab.shared.ErrorCode;
import com.peergrab.shared.Money;
import com.peergrab.shared.SnowflakeIdGenerator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * 发布任务用例：一个本地事务内完成资金托管与任务发布。
 *
 * 这是模块化单体最大的红利——托管扣款、复式记账、托管单、任务状态
 * 全在同一个数据库事务里，不需要任何分布式事务。
 * 拆微服务后这一段就必须改成 Seata TCC 或 Saga 补偿（见架构文档第 12 节）。
 *
 * 事务边界画在应用层而不是领域层：领域对象只负责业务规则，
 * 不知道"事务"这个技术概念的存在。
 *
 * 金额来源分两条路（P5）：
 *   - 带取送楼栋：服务端报价 {@link ErrandPricingService} 是唯一金额来源，
 *     客户端传的 rewardCents 被忽略（防止改价）；
 *   - 不带楼栋（legacy）：沿用客户端 rewardCents，兼容历史调用与老前端。
 */
@Service
public class PublishErrandService {

    private static final Logger log = LoggerFactory.getLogger(PublishErrandService.class);
    /** 名额键 TTL 给足，避免任务还没被抢完 Redis 键就过期了；回退重开时复用同一 TTL。 */
    private static final long SLOT_TTL_SECONDS = GrabSlotStore.DEFAULT_SLOT_TTL_SECONDS;

    private final ErrandRepository errandRepository;
    private final PublishRequestRepository publishRequests;
    private final WalletRepository walletRepository;
    private final GrabSlotStore grabSlotStore;
    private final SnowflakeIdGenerator idGenerator;
    private final ErrandCache cache;
    private final CacheEvictSupport cacheEvict;
    private final ErrandPricingService quoteService;
    private final ActorRolePolicy rolePolicy;

    @org.springframework.beans.factory.annotation.Autowired
    public PublishErrandService(ErrandRepository errandRepository,
                                PublishRequestRepository publishRequests,
                                WalletRepository walletRepository,
                                GrabSlotStore grabSlotStore,
                                SnowflakeIdGenerator idGenerator,
                                ErrandCache cache,
                                CacheEvictSupport cacheEvict,
                                ErrandPricingService quoteService,
                                ActorRolePolicy rolePolicy) {
        this.errandRepository = errandRepository;
        this.publishRequests = publishRequests;
        this.walletRepository = walletRepository;
        this.grabSlotStore = grabSlotStore;
        this.idGenerator = idGenerator;
        this.cache = cache;
        this.cacheEvict = cacheEvict;
        this.quoteService = quoteService;
        this.rolePolicy = rolePolicy;
    }

    public record Command(long campusId, long publisherId, ErrandType type,
                          String title, long rewardCents, int slotTotal, String requestId,
                          Long pickupBuildingId, Long deliveryBuildingId,
                          Integer pickupFloor, Integer deliveryFloor) {

        /** Existing in-process callers without a key keep their non-retryable behavior. */
        public Command(long campusId, long publisherId, ErrandType type,
                       String title, long rewardCents, int slotTotal) {
            this(campusId, publisherId, type, title, rewardCents, slotTotal,
                    UUID.randomUUID().toString(), null, null, null, null);
        }

        /** Legacy 发布（无取送楼栋）保持原构造语义。 */
        public Command(long campusId, long publisherId, ErrandType type,
                       String title, long rewardCents, int slotTotal, String requestId) {
            this(campusId, publisherId, type, title, rewardCents, slotTotal, requestId,
                    null, null, null, null);
        }

        /** 任一位置字段出现就走服务端报价路径。 */
        public boolean hasLocation() {
            return pickupBuildingId != null || deliveryBuildingId != null
                    || pickupFloor != null || deliveryFloor != null;
        }
    }

    /** quote 为 null 表示 legacy 发布（无楼栋），presentation 按 null 省略报价展示。 */
    public record Result(long errandId, ErrandStatus status, long frozenCents,
                         ErrandPricingService.Quoted quote) {
        public Result(long errandId, ErrandStatus status, long frozenCents) {
            this(errandId, status, frozenCents, null);
        }
    }

    /**
     * rollbackFor 必须显式写 Exception.class：
     * Spring 默认只对 RuntimeException 回滚，checked 异常不会触发回滚，
     * 这是 @Transactional 六种失效场景里最常见的一种。
     */
    @Transactional(rollbackFor = Exception.class)
    public Result publish(Command cmd) {
        // A task has one current runner, one confirmation window and one escrow order.
        // Until those models support multiple independent runners, reject extra slots.
        if (cmd.slotTotal() != 1) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "slotTotal must be 1");
        }
        // 仲裁员是争议裁决者，不能同时成为交易当事人。
        rolePolicy.requireTradable(cmd.publisherId());
        if (cmd.campusId() <= 0 || cmd.publisherId() <= 0 || cmd.type() == null
                || cmd.title() == null || cmd.title().isBlank()
                || cmd.title().length() > 64
                || !validRequestId(cmd.requestId())) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "invalid errand details");
        }
        boolean hasLocation = cmd.hasLocation();
        if (hasLocation && (cmd.pickupBuildingId() == null || cmd.deliveryBuildingId() == null)) {
            // 半套位置无法报价：明确要求服务端报价，而不是悄悄退回客户端金额。
            throw new BizException(ErrorCode.QUOTE_REQUIRED, "取件楼栋与送达楼栋必须同时提供");
        }
        if (!hasLocation && cmd.rewardCents() <= 0) {
            throw new BizException(ErrorCode.INVALID_ARGUMENT, "rewardCents must be positive");
        }

        // 报价先于 claim：楼栋/规则非法时快速失败，不留下幂等登记行。
        ErrandPricingService.Quoted quoted = hasLocation
                ? quoteService.quote(new ErrandPricingService.Command(
                        cmd.campusId(), cmd.type(), cmd.pickupBuildingId(),
                        cmd.deliveryBuildingId(), cmd.pickupFloor(), cmd.deliveryFloor()))
                : null;
        // 带楼栋时唯一金额来源是服务端报价；legacy 才信任 rewardCents。
        Money reward = quoted == null
                ? Money.ofCents(cmd.rewardCents())
                : Money.ofCents(quoted.quote().feeCents());

        String payloadHash = payloadHash(cmd);
        PublishRequestRepository.Claim claim = publishRequests.claimAndLock(
                cmd.publisherId(), cmd.requestId(), payloadHash);
        if (!payloadHash.equals(claim.payloadHash())) {
            throw new BizException(ErrorCode.DUPLICATE_REQUEST,
                    "X-Request-Id reused with different publish details");
        }
        if (claim.errandId() != null) {
            // 幂等重放必须返回任务当前真实状态，否则任务已结算/取消时前端仍显示可取消的 PUBLISHED。
            Errand current = errandRepository.findById(claim.errandId()).orElse(null);
            ErrandStatus currentStatus = current == null
                    ? ErrandStatus.PUBLISHED : current.status();
            long frozenCents = current == null ? reward.cents() : current.reward().cents();
            return new Result(claim.errandId(), currentStatus, frozenCents,
                    replayQuote(current));
        }

        // The claim's unique key and row lock are acquired before any wallet row.
        // Same-key competitors wait for this transaction, then replay its committed ID.
        long errandId = idGenerator.nextId();

        // 发布方账户来自受控账户体系，缺失账户应在注册/初始化时建好；这里只做存在性校验。
        WalletAccount publisherAccount = walletRepository
                .findByOwner(cmd.publisherId(), AccountType.USER)
                .orElseThrow(() -> new BizException(ErrorCode.ACCOUNT_NOT_FOUND, "publisher=" + cmd.publisherId()));
        // 每个任务一对独立系统账户：托管户接收本任务资金，佣金户在结算/仲裁时入账。
        // 两者都在发布事务内幂等创建，新账户尚未被其它事务看见，不会形成锁序环。
        WalletAccount escrowAccount = walletRepository.ensureAccount(errandId, AccountType.ESCROW);
        walletRepository.ensureAccount(errandId, AccountType.COMMISSION);

        // 同一事务中按 ID 锁账户，再转账和写借贷流水。
        String bizNo = LedgerEntry.escrowBizNo(errandId);
        WalletPosting.post(walletRepository, idGenerator, bizNo, LedgerEntry.RefType.ESCROW,
                errandId, List.of(
                        WalletPosting.Leg.debit(publisherAccount.id(), cmd.publisherId(), reward),
                        WalletPosting.Leg.credit(escrowAccount.id(), cmd.publisherId(), reward)));

        // 3. 托管单置 HELD
        walletRepository.insertEscrow(EscrowOrder.held(
                idGenerator.nextId(), cmd.campusId(), errandId, cmd.publisherId(), reward));

        // 4. 任务落库并发布。先 DRAFT 再 CAS 到 PUBLISHED，
        //    这样状态机的 DRAFT -> PUBLISHED 流转在数据库里也有真实痕迹
        Errand errand = quoted == null
                ? Errand.draft(errandId, cmd.campusId(), cmd.publisherId(),
                        cmd.type(), cmd.title(), reward, cmd.slotTotal())
                : Errand.draft(errandId, cmd.campusId(), cmd.publisherId(),
                        cmd.type(), cmd.title(), reward, cmd.slotTotal(),
                        quoted.quote().pickupBuildingId(), quoted.quote().deliveryBuildingId(),
                        quoted.quote().pickupFloor(), quoted.quote().deliveryFloor(),
                        quoted.quote().distanceMeters(), quoted.quote().pricingRuleId(),
                        quoted.quote().feeCents());
        errandRepository.insert(errand);

        long versionBeforePublish = errand.version();
        errand.publish(versionBeforePublish);
        int published = errandRepository.casPublish(errandId, versionBeforePublish);
        if (published == 0) {
            throw new BizException(ErrorCode.STALE_VERSION, "publish failed, errandId=" + errandId);
        }
        errandRepository.appendStatusLog(errandId, ErrandStatus.DRAFT, ErrandStatus.PUBLISHED,
                0, cmd.publisherId());

        if (publishRequests.complete(cmd.publisherId(), cmd.requestId(), errandId) != 1) {
            throw new IllegalStateException("publish claim was not completed: " + cmd.requestId());
        }

        // Redis is a hint. Database CAS handles a missing slot and DB lookup handles a
        // missing Bloom entry, so both external writes can happen after the DB commits.
        // This also removes network waits from the transaction that holds wallet locks.
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            throw new IllegalStateException("publish requires transaction synchronization");
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                Errand committed = null;
                try {
                    committed = errandRepository.findById(errandId).orElse(null);
                } catch (RuntimeException e) {
                    log.warn("published task committed but post-commit status lookup failed errandId={}",
                            errandId, e);
                }
                try {
                    if (committed != null && committed.status() == ErrandStatus.PUBLISHED
                            && committed.slotAvailable()) {
                        grabSlotStore.initSlot(errandId, cmd.slotTotal(), SLOT_TTL_SECONDS);
                    }
                } catch (RuntimeException e) {
                    log.warn("published task committed but Redis slot init failed errandId={}",
                            errandId, e);
                }
                if (committed != null) {
                    registerBloomWithRetry(errandId);
                }
            }
        });
        // A previous read could have cached this new ID as absent.
        cacheEvict.evictAfterCommit(errandId);

        return new Result(errandId, ErrandStatus.PUBLISHED, reward.cents(), quoted);
    }

    /**
     * 幂等重放时按任务上持久化的位置快照重建报价（楼栋/规则若已停用则返回 null，
     * 不影响重放本身成功——回复里的金额以任务快照为准）。
     */
    private ErrandPricingService.Quoted replayQuote(Errand errand) {
        if (errand == null || !errand.hasLocation()) {
            return null;
        }
        try {
            return quoteService.quote(new ErrandPricingService.Command(
                    errand.campusId(), errand.type(),
                    errand.pickupBuildingId(), errand.deliveryBuildingId(),
                    errand.pickupFloor(), errand.deliveryFloor()));
        } catch (RuntimeException e) {
            log.warn("幂等重放无法重建报价（按任务快照金额返回）errandId={}", errand.id(), e);
            return null;
        }
    }

    /**
     * 发布已提交后把任务登记到布隆索引。登记失败不能让已提交的发布回报失败，
     * 但也不能只留一条 warn：短退避重试后再放弃，残余遗漏由周期全量校准与抽样审计兜底。
     */
    private void registerBloomWithRetry(long errandId) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (cache.registerExisting(errandId)) {
                    return;
                }
            } catch (RuntimeException e) {
                log.warn("published task committed but Bloom registration failed attempt={} errandId={}",
                        attempt, errandId, e);
            }
            try {
                Thread.sleep(25L * attempt);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warn("published task committed but Bloom registration deferred after retries errandId={}", errandId);
    }

    /**
     * 幂等指纹：legacy 路径保持历史拼接顺序（rewardCents 参与），
     * 报价路径不包含被忽略的客户端金额，只包含服务端会真正使用的取送信息。
     */
    static String payloadHash(Command cmd) {
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            String canonical;
            if (cmd.hasLocation()) {
                canonical = cmd.campusId() + "\u0000" + cmd.type().name() + "\u0000QUOTE\u0000"
                        + cmd.slotTotal() + "\u0000" + cmd.title()
                        + "\u0000" + cmd.pickupBuildingId()
                        + "\u0000" + cmd.deliveryBuildingId()
                        + "\u0000" + floorOrDefault(cmd.pickupFloor())
                        + "\u0000" + floorOrDefault(cmd.deliveryFloor());
            } else {
                canonical = cmd.campusId() + "\u0000" + cmd.type().name() + "\u0000"
                        + cmd.rewardCents() + "\u0000" + cmd.slotTotal() + "\u0000" + cmd.title();
            }
            return HexFormat.of().formatHex(sha.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable", impossible);
        }
    }

    private static int floorOrDefault(Integer floor) {
        return floor == null ? 1 : floor;
    }

    private static boolean validRequestId(String requestId) {
        if (requestId == null || requestId.isEmpty() || requestId.length() > 128) return false;
        for (int i = 0; i < requestId.length(); i++) {
            char value = requestId.charAt(i);
            if (value < 0x21 || value > 0x7e) return false;
        }
        return true;
    }
}
