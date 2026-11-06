# 钱包账户拓扑：每单托管户与佣金户

> 状态：已实施（2026-10）；2026-11 企业化增强追加 `PLATFORM(owner_id=0)` 运营户、`wallet_hold` 提现冻结、`wallet_account_archive` 账户归档与对账 L4（见 §9–§10）。

## 1. 背景

旧模型只有两个全局系统账户：

| 账户 | owner_id | 用途 |
| --- | ---: | --- |
| `ESCROW` | `-1` | 所有 HELD 托管单的资金汇总 |
| `COMMISSION` | `-2` | 所有已结算佣金的汇总 |

发布、结算、退款、仲裁和批量自动结算都会更新这两行。资金正确性没有问题，但所有结算在数据库层串行争用同一对行锁；S4 短批次实测只有约 32–57 TPS，批量页越大，单事务持有这两行锁的时间越长。

## 2. 决定

每个任务在发布事务内创建一对独立账户：

| 账户 | `owner_id` | `owner_type` | 初始余额 |
| --- | --- | --- | ---: |
| 任务托管户 | `errand_id` | `ESCROW` | 0（发布过账后等于悬赏额） |
| 任务佣金户 | `errand_id` | `COMMISSION` | 0（结算/仲裁时入账） |

- 账户仍存于 `wallet_account`，由 `uk_owner(owner_id, owner_type)` 唯一约束；不新增表/列。
- 开户通过 `WalletRepository.ensureAccount(ownerId, type)` 幂等完成，插入使用 `ON DUPLICATE KEY UPDATE`。
- 发布事务内：创建两个账户 → 发单人扣款 → 任务托管户入账 → 写 `escrow_order` → 任务 DRAFT→PUBLISHED。
- 结算/退款/仲裁/批量结算都通过 `(errand_id, ESCROW/COMMISSION)` 查本任务账户，不再有全局系统户查找，也不做“缺账户回退共享户”。
- 旧 `-1/-2` 行只作为历史流水归属保留；新代码不再读写。
- **`PLATFORM` 运营户**（V6）：固定 `owner_id=0`、`owner_type='PLATFORM'`，是虚拟资金池——充值资金从它扣出、提现资金转入它；不对应真实银行账户。
- **冻结余额**（V6）：`wallet_account` 的 `frozen` 列承载提现冻结；每笔冻结在 `wallet_hold` 有一行（`HELD/RELEASED/REFUNDED`），冻结/解冻不写账本流水。
- **账户归档**（V8）：终态任务超过保留期后，零余额的 ESCROW/COMMISSION 账户搬入 `wallet_account_archive` 并删源行（见 §10）。

## 3. 不变量

1. `ESCROW` 账户的 `available` 等于该任务 `HELD` 托管单金额；结算/退款后归零。
2. `COMMISSION` 账户余额等于该任务已结算/仲裁产生的佣金；退款任务保持 0。
3. 所有账户 `available >= 0`（`ck_balance`），金额以整数分存储。
4. 每笔资金动作的 `wallet_ledger` 借贷平衡；`uk_biz_direction` 保证同一业务同一账户同一方向只记一次。
5. 对账 L2 按账户逐个核对“快照 == 流水净额”；L3 继续按托管单断闭环。
6. **冻结守恒**：每个用户账户的 `frozen` 等于其 `wallet_hold(status='HELD')` 金额之和；提现通过后冻结清零并转出到 `PLATFORM`，拒绝/超时则解冻回 `available`。
7. **支付守恒**：充值只从 `PLATFORM` 扣、提现只转入 `PLATFORM`；平台户与用户户之间的每笔转移都有唯一 `biz_no`（`recharge:{orderId}`、`withdraw:{withdrawId}`）和两腿流水，重复提交不重复转账。

## 4. 锁序与并发

- 任务状态 CAS：`DELIVERED → SETTLED`；
- 托管单状态 CAS：`HELD → RELEASED/REFUNDED`；
- 多账户过账按账户 ID 升序 `SELECT ... FOR UPDATE`；
- 批量结算在一个事务里锁本页各任务的账户，不再锁全局共享户；在线结算与批量结算仍使用各自路径。
- 提现审批（V6）在同一事务里先锁用户钱包、再锁 `PLATFORM` 户（按账户 ID 升序）；提现申请只改用户账户 `available → frozen`，不动账本流水。

## 5. 收益与代价

**收益**

- 消除全局系统户行锁热点；不同任务的结算可以并行。
- 每个任务的托管/佣金余额可以直接按账户核对，审计更直观。
- 批量结算锁的是本页任务账户，不再阻塞其他任务的结算。

**代价**

- `wallet_account` 行数随任务数增长（每任务 2 行）；已用 `AccountArchiveJob`（V8）归档终态任务的零余额账户来抑制增长，但归档后账户查询需同时看 `wallet_account` 与 `wallet_account_archive`。
- 对账 L2 从“两个系统户”变为“每个任务两个账户”，SQL 聚合仍需按账户进行；新增 L4 冻结口径还要对 `wallet_hold` 做一次聚合。
- 旧库升级由 Flyway `V1` baseline + `V2+` 完成；`migrate-wallet-per-errand.sql` 是 Flyway 之前的历史脚本，只在旧版（无 Flyway）卷上按历史步骤使用，之后不再执行。

## 6. 迁移与回滚

- 新库：`init.sql` 不再预置 `-1/-2`，由发布路径创建每单账户。
- 旧库：停 app/worker、备份、执行 `migrate-wallet-per-errand.sql`。脚本只处理 `status='HELD'` 的托管单，把共享 `ESCROW(-1)` 余额转入每单托管户，补每单 `COMMISSION` 账户，并写 `wallet-migrate:{errandId}` 借贷流水；脚本幂等。
- 迁移后运行 `verify_fund.sql` 的 L1/L2/L3 和一次发布/结算 smoke。
- 回滚：恢复迁移前数据库备份 + 回滚应用代码；迁移脚本不删除旧账户/旧流水。

## 7. 备选方案

**系统账户分片**：保留共享语义，把 `ESCROW/COMMISSION` 各拆 N 个分片账户，按 `errand_id` 哈希路由。改动较小，但仍是“分片内共享”；批量结算若锁住全部分片，仍可能和在线结算争用。为了彻底消除共享系统户热点，选择每单账户。

## 8. 相关代码位置

- `peergrab-backend/peergrab-domain/src/main/java/com/peergrab/domain/wallet/ports/WalletRepository.java`
- `peergrab-backend/peergrab-infrastructure/src/main/java/com/peergrab/infrastructure/persistence/JdbcWalletRepository.java`
- `peergrab-backend/peergrab-application/src/main/java/com/peergrab/application/usecase/PublishErrandUseCase.java`
- `peergrab-backend/peergrab-application/src/main/java/com/peergrab/application/usecase/SettleErrandUseCase.java`
- `peergrab-backend/peergrab-application/src/main/java/com/peergrab/application/usecase/RefundErrandUseCase.java`
- `peergrab-backend/peergrab-application/src/main/java/com/peergrab/application/usecase/ArbitrateSettleStep.java`
- `peergrab-backend/docker/init.sql`
- `peergrab-backend/docker/migrate-wallet-per-errand.sql`

## 9. PLATFORM 运营户、提现冻结与账户归档（2026-11）

| 能力 | 表/代码 | 语义与不变量 |
| --- | --- | --- |
| 平台运营户 | `wallet_account(id=1000, owner_id=0, owner_type='PLATFORM')`（V6 seed） | 充值资金的来源、提现资金的去向；虚拟资金池，只做内部账账对账 |
| 充值 | `recharge_order`、`RechargeUseCase`、`MockPaymentGatewayAdapter` | Mock 渠道同步成功 → `PLATFORM` 扣减、用户 `USER` 入账、两腿流水 `recharge:{orderId}`；`uk_recharge_biz` 幂等 |
| 提现申请 | `withdraw_request`、`wallet_hold`、`RequestWithdrawUseCase` | `available → frozen` + `wallet_hold(HELD)`；不写流水；同 requestId 重试返回已有申请 |
| 提现审核 | `ApproveWithdrawUseCase` / `RejectWithdrawUseCase` | 通过：提现单 CAS、`frozen` 扣减、`PLATFORM` 入账、两腿流水 `withdraw:{withdrawId}`、hold `HELD→RELEASED`；拒绝：解冻回 `available`、hold `HELD→REFUNDED` |
| 待审超时 | `PendingWithdrawExpiryJob` | 超过 `retention.pending-withdraw-days=7` 的 `PENDING` 提现自动取消并解冻 |
| 账户归档 | `wallet_account_archive`（V8）、`AccountArchiveJob` | 终态任务超过 `retention.account-archive-days=90` 后，把**零余额且无 HELD 托管单**的 ESCROW/COMMISSION 搬入归档表并删源行；`FOR UPDATE SKIP LOCKED` + 单事务；流水/托管单不归档 |

**为什么提现用冻结而不是直接转移**：提现需要人工审核，审核期间钱必须“既不能在用户可用余额里、也不能已经进入平台户”。冻结正好表达这个中间态；冻结不写流水，所以不会破坏用户户“总额 == 最新流水 `balance_after`”的口径，冻结与 `wallet_hold` 的对应关系交给对账 L4。

## 10. 对账层次（含 L4）

| 层 | 校验 | 代码 | 差异落点 |
| --- | --- | --- | --- |
| L1 | 全局 `SUM(DEBIT) == SUM(CREDIT)` | `ReconRepository.debitMinusCredit()` | `recon_diff(DEBIT_CREDIT)` |
| L2 | 每单系统账户 `available + frozen` == 流水净额；用户户“最新流水 vs 快照 + 版本” | `findSnapshotDiffs()`、`findUserBalanceDiffs()` | `recon_diff(SNAPSHOT/USER_SNAPSHOT)` |
| L3 | 托管闭环：`RELEASED/REFUNDED` 有对应流水，终态任务不得仍有 HELD | `findEscrowClosureDiffs()` | `recon_diff(ESCROW_CLOSURE)` |
| L4 | 冻结口径：`wallet_account.frozen == SUM(wallet_hold WHERE status='HELD')` | `findHoldDiffs()` | `recon_diff(HOLD_SNAPSHOT)` |

- 归档后仍可对账：归档只搬“快照行”，`wallet_ledger` 与 `escrow_order` 不动，L1/L2（按现有账户）/L3 语义不变；L2 的“系统账户快照 == 流水净额”在归档后对已归档账户不再逐行校验，而是以归档时的零余额为界（源行删除前已断言余额为 0）。
- 缺口：`bench/scripts/verify_fund.sql` 目前只覆盖 L1/L2/L3（S4 资金专项），L4 只有 `ReconciliationJob` 落 `recon_diff`；脚本补 L4 属于后续项。