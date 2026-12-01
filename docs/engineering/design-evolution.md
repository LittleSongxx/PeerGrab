# PeerGrab 设计演进记录

> 历史模块名称保留其当时语境；2026-11-17 起的当前结构以[传统分层改造记录](../architecture/传统分层改造实施路线.md)为准。

> 工程决策与踩坑档案。记录“当时为什么这样做、后来被什么事实推翻、最后怎么修”，面向后续维护者，不承担教程和业务介绍职责。
>
> 口径：本文只写仓库里能核对到的代码、配置、提交与报告。**不新造性能数字**；引用到的数字都注明来源文件。2026-11-04 清理后，旧轮次数字只作演进背景，当前基线统一以[最终评测](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)为准；历史报告与旧工具手册已删除。
>
> 基线：P1–P13 的已提交代码基线为 `5c1ecec`（2026-10-28）。**P14“企业化增强”已在分支 `feature/enterprise-hardening` 完成，并部署到 ECS 验证：Flyway V1→V10（含旧卷 grab_request 补建）、465 项测试/42 IT 全绿；2026-11-06 完成 VPC 跨机 S2/S4/S5/S6 复测；当前 `codex/traditional-layering` 分支为 504 项/47 IT、V1–V11**，本文把它单列为一期，不与改造前能力混写。仓库公开历史从 2026-09-26 的 `4e7729d` 开始；更早的 P1–P7 只能从源码注释、模块结构和文档修复轮次归纳，**不是官方路线图，也不能按本仓库提交时间排序**。

## 1. 文档定位：四份文档各回答什么

| 文档 | 回答的问题 | 不回答的问题 |
| --- | --- | --- |
| [根 README](../../README.md) | 项目是什么、怎么跑、当前上线与实测状态 | 为什么这样设计、踩过哪些坑 |
| [最终评测](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md) | 当前读容量、结算、自动结算、故障与抢单基线 | 演进背景中的历史数字只作对照，不当作当前口径 |
| [架构设计与技术选型](../architecture/架构设计与技术选型.md) | 当前代码的模块、链路、选型与边界 | 历史决策顺序、失败方案 |
| [压测方法论](../benchmark/methodology.md) / [压测设计](../architecture/design-benchmark.md) | 怎么设计实验、怎么读数字、怎么报告 | 业务链路为什么这么写 |
| 本文 | 分期交付、关键取舍、踩坑与门禁缺口 | 完整教程、逐行代码讲解 |

本文与 [不变式与对照实验](../architecture/invariants-and-control-experiments.md) 的分工：本文讲“为什么变成现在这样”，不变式文档讲“现在必须始终成立什么、用什么实验证明”。

## 2. 一句话定位与技术底座

PeerGrab 是校园跑腿悬赏交易平台：发布即托管、多人抢一个名额、履约后结算、取消退款、争议仲裁，外加信用分、缓存、可靠异步与实时通知。业务链路短，但每个环节都落在并发与一致性的硬点上：抢单超卖可以直接数出来，资金借贷不平可以直接查出来。

运行形态是**模块化单体 + 双进程**：

- 7 个 Maven 模块（当前 `peergrab-backend/pom.xml`；历史 P1 阶段为 10 个，模块已合并）：`shared`、`domain`、`application`、`infrastructure`、`presentation`、`bootstrap`、`worker` 进入运行包；`bench` 是压测客户端，`sharding-lab` 是离线分片实验，`txmsg-lab` 是事务消息协议仿真，三者都不进入 API/Worker。
- API（`peergrab-bootstrap`，8080）与 Worker（`peergrab-worker`，8082）复用 `application`/`domain`，只装配不同的适配器与调度器。
- 单 MySQL 库承载任务、托管、账户、复式流水、本地消息、资金 outbox、通知与 JWT 会话；Redis 与 RocketMQ 都是可重建或可补偿的派生状态。

## 3. 技术栈：落地与原因

> 仓库里没有可核对的“原始设计稿”。下表因此不设“设计稿”列，只写**实际落地**与**能核对到的原因**。

| 项 | 实际落地 | 为什么这样落地 | 代价 / 边界 |
| --- | --- | --- | --- |
| 运行时 | Java 21；Spring Boot 3.5.8 | 父 POM 固定 `java.version=21`、`spring.boot.version=3.5.8`；Java 21 的虚拟线程用于集成测试与压测客户端 | 生产仍以平台线程为主，虚拟线程不是全站加速器 |
| 架构 | 六边形分层；`domain` 只依赖 JDK | ArchUnit 三条规则守“领域无框架、端口在 domain、model 不依赖 ports” | 边界靠测试与评审，不靠编译期模块系统 |
| 模块 | 运行包 7 个 + `bench` + `sharding-lab` + `txmsg-lab` | 压测、分片与事务消息仿真不污染运行包；API/Worker 复用同一套用例 | 多模块构建比单模块重 |
| 持久层 | JdbcTemplate，手写 SQL | 抢单/结算核心是带条件 CAS，`affectedRows` 语义直接；POM 注释明确“MyBatis-Plus 留到需要替换仓储 API 时再引入” | SQL 与方言绑定，换库要改适配器 |
| 事务 | 应用层 `@Transactional` / `TransactionTemplate`；事务步骤单独成 Bean | 同类自调用会绕过 Spring 代理；Redis 补偿必须在事务外 | 事务边界分散在用例与 Step 类，需要约定 |
| Redis 客户端 | Lettuce + Redisson | Lua/EVAL、ZSET、String 用 Lettuce；布隆重建锁仍用 Redisson；详情重建锁已改为 `SET NX PX + token Lua compare-delete` | 两套客户端增加连接池与观测复杂度 |
| 消息 | `rocketmq-client-java 5.2.0`，Broker 5.3.1 | 只有 5.x gRPC 客户端支持任意时间定时消息；4.x 固定 delay level 做不到“5 分钟后” | 单 Broker；故障时靠 DB 扫描兜底 |
| 一致性 | 同库本地消息表 + 资金事件 outbox + DB 扫描 | 延迟消息与业务事务要同库提交；不引入分布式事务 | 扫描有延迟；outbox 有积压与老化 |
| 鉴权 | 本机默认 Redis Session；生产 `peergrab.auth.mode=jwt`，MySQL 会话为真值 | Redis 故障时仍能校验已签发 JWT；refresh token 一次性轮换、只存 SHA-256 | 每请求查 MySQL，用 `resolve-cache-ms` 本地正结果缓存缓解 |
| 缓存 | 单 Redis、`shards=1`、逻辑过期 + 互斥重建 + 空值 + Bloom + 延迟双删 | 当前单 Redis 实例，多分片只增写放大；缓存不参与抢单裁决 | 冷态 P99 可能高于无缓存；双删只缩小窗口 |
| 分片 | ShardingSphere 5.5.2 只在 `peergrab-sharding-lab` | 运行链路仍是单库；分片规则与算法先离线验证 | 未进生产，不能宣称已分片 |
| 限流 | Sentinel 1.8.8，按 `errandId` 热点参数限流；可切本地固定窗口 | 在 Redis Lua 与 DB CAS 之前挡掉过热流量 | 限流不决定谁抢中；实例级阈值，多实例需重新定参 |
| 金额 | `long` 分；佣金用 `BigDecimal` 十进制乘、`RoundingMode.DOWN` | 避免二进制浮点在 0.29 等费率上少 1 分；余数归跑腿保证“跑腿 + 佣金 == 托管” | 仍无多币种、无部分结算 |
| 前端 | React 18.3 / TypeScript / Vite 5.4 | 后端下发 `role/availableActions`，前端不写第二份状态机 | 前端仍要处理 WS 降级与轮询 |
| 可观测 | Micrometer/Prometheus；Compose observability overlay + 11 条告警 | 指标覆盖 JVM、HTTP、Hikari、业务结果、outbox、延迟消息、对账差异、双删失败 | 无 tracing、无日志聚合、无 Alertmanager |
| 部署 | 单 ECS、Docker Compose；生产只发布前端端口到宿主回环 | 演示与教学定位，单机成本最低 | 无中间件高可用、无自动故障转移 |
| 时区 | app/worker 容器 `TZ=Asia/Shanghai` | 对账、信用校准、保留清理 cron 按东八区解释 | 代码内仍应避免隐式依赖 JVM 默认时区 |

## 4. P1–P14：分期、取舍与验证

> **历史阶段说明**：P1–P13 描述的是当期状态，其中 Sentinel 限流、无用户表、三层对账、Redis-only 候选队列等已在 P14 被替换或扩展；**当前态以 §7 进度快照与 [design-benchmark](../architecture/design-benchmark.md) 为准**，本节不逐条回改历史记录。

> **分期来源说明**：P1–P7 为早期迭代，公开提交自 P8 阶段起可逐项核对；P1–P7 的分期编号来自源码注释与历史报告归档，交付细节以当期报告为准。P8–P10 可按提交与报告逐项核对；P11 是 2026-10 的每单账户模型，已提交为 `9a8159d`，并有迁移脚本、ADR 与本机 IT 观测报告；尚无 ECS/批量结算独立压测。下面的“验证”既引用当期报告，也引用今天仍可复跑的测试；两者会明确区分。

### P1：骨架与发布托管

**交付内容**

- Maven 多模块与六边形分层；`domain` 零框架依赖，ArchUnit 三条规则进测试。
- 发布即托管：`publish_request` 先占幂等位，钱包按账户 ID 排序锁，复式过账，托管单 `HELD`，任务 `DRAFT→PUBLISHED` CAS，状态日志同事务。
- 提交后才做 Redis 名额初始化、Bloom 登记与缓存失效；Redis/Bloom 失败只告警，DB 是唯一真值。

**关键取舍**

- **模块化单体，不拆微服务**：托管、账本、状态、outbox 都在同一 MySQL 本地事务内闭环，拆开就要引入分布式事务。
- **领域层不知道事务**：事务边界画在应用层，领域对象只表达规则；这让同一套规则能被 API 与 Worker 复用。
- **Redis 是提示，不是账本**：发布提交后写 Redis；写失败不影响发布结果，后续由 DB CAS 兜底。

**验证与数字**

- 现行 `PublishIdempotencyIT.samePublisherAndKeyCreateAndChargeExactlyOnce`：12 个并发同键请求只产生 1 个任务 ID、2 条 `escrow:{id}` 流水，发单人余额只扣一次（10,000→9,900 分）。
- 现行 `ArchitectureRuleTest`：领域无框架依赖、端口位于 domain、model 不依赖 ports，三条规则通过。
- P1 当期的测试数量在仓库文档中没有单独记录，本文不补数字。

### P2：抢单闭环

**交付内容**

- 四层防护：L1 热点限流 → L2 信用/在途资格 → L3 Redis Lua 原子预占 → L4 MySQL `status+version` CAS + `grab_record` 双唯一索引终裁。
- 失败回补 Redis 名额；失败者进候选队列；抢中后登记首轮确认超时消息。
- `grab_record` 同时用 `uk_errand_round_seq`、`uk_errand_round_user` 管名额与同用户重复，另有 `uk_errand_request` 管请求幂等。

**关键取舍**

- **Lua + DB CAS 双保险，而不是分布式锁**：要的是“名额守恒”，不是“互斥”；锁丢失时 CAS 与唯一索引仍能兜住。
- **Lua 成功但 DB 失败必须回滚名额**：补偿放在事务外，事务已回滚，补偿是独立动作；不回滚就会名额泄漏。
- **唯一索引必须带 round**：同一任务回退/递补后 round 自增，索引语义从“同一名额只能占一次”精确为“同一轮内同一名额只能占一次”。
- **候选队列是失败后的路径，不是第五层防护**：它不参与同步裁决，不能拿来把四层说成五层。

**验证与数字**

- 现行 `GrabConcurrencyIT.spike_2000_concurrent_only_one_wins`：2,000 并发抢 1 个名额，应用层成功数 = 1，数据库 `GRABBED` 记录数 = 1，超卖 0，Redis 剩余名额与 DB 一致。
- 现行 `OversellControlExperimentIT` 用错误实现做反向验证：实验 A 把 Lua 拆成 GET/判断/DECR，实验 B 再把 DB 改成无条件 UPDATE；数字已在隔离环境回填（Redis 通过 14、名额余 -13；无条件 UPDATE 成功 22），见 [不变式文档实测表](../architecture/invariants-and-control-experiments.md#4-实测记录2026-10-19隔离-mysqlredis)。

### P3：资金与异步

**交付内容**

- 结算、退款、仲裁三条资金路径；结算佣金向下取整、余数归跑腿。
- 资金三道幂等闸门：任务状态 CAS、托管单状态 CAS、账本业务号唯一（`uk_biz_direction`）。
- 本地消息表 + RocketMQ 延迟消息主通道 + DB 扫描兜底；资金事件 outbox 与账务同事务。
- 三层对账：L1 借贷平衡、L2 系统户/用户户快照、L3 托管闭环；差异落 `recon_diff`。
- 审计日志历史上用 `REQUIRES_NEW`；V11 起改为资金事务内 `MANDATORY` 写入 + 唯一键幂等。批量自动结算把一页到期任务合并过账。

**关键取舍**

- **同库事务优先于“先进架构”**：资金正确性靠本地事务、唯一键与对账，不靠分布式事务框架。
- **延迟消息与 outbox 分工**：需要延迟的用本地消息表 + 定时消息；不需要延迟的资金事件用 outbox 普通 Topic。
- **批量结算换吞吐，但放大锁持有**：单页批量减少事务数，却让共享 ESCROW/COMMISSION 行锁持有更久；这是 P3 当期的明确边界。**历史口径**：本条描述共享系统户模型，2026-10 的 P11 改为每单账户后“共享行锁”不再是当前态，历史事实保留不改写。
- **提交后副作用逐项隔离**：缓存、榜单、推送失败只计数告警，不回滚已提交资金；资金审计已在同一事务内，失败会回滚。

**验证与数字**

- 现行 `SettleConcurrencyIT.concurrent_settle_same_errand`：200 并发结算同一任务，恰好 1 次成功，`settle:{id}` 流水恰好 3 条，跑腿余额只增加 1900 分。
- 现行 `AutoSettleBatchIT`：2 个到期任务批量结算，2/2 成功；重复调用返回 `(0, 2)`，不重复入账；L1/L2/L3 全绿。
- 当前 S4（2026-11-06，VPC 私网、64 个独立跑腿钱包）：500/64 **304.2 TPS、P99 328.6ms、0 错误**；200/32 同机 257.9 TPS、P99 193.7ms；均为短批次，不是稳态 QPS（[根 README](../../README.md#实测与边界)）。历史 218.6/387.7 是改造前基线。

### P4：鉴权与实时

**交付内容**

- 双鉴权实现：本机 Redis Session，生产 JWT + MySQL `auth_token_session` 真值；refresh token 256 位随机、DB 只存 SHA-256、一次一用轮换。
- WebSocket：握手 query token + Origin 白名单；每次推送前复核会话；本机连接推送 + Redis Pub/Sub 跨副本；有界队列丢事件只降级。
- `availableActions` 由服务端按身份与状态计算；前端不写第二份状态机。
- 仲裁员角色策略：不能发布、不能抢单、不能裁决自己是当事人的争议。

**关键取舍**

- **JWT 保持服务端状态**：换取“Redis 故障仍能鉴权、退出即吊销”；代价是每请求查 MySQL，用本地正结果缓存缓解。
- **没有用户表**：身份来自 token，仲裁员由配置指定；这让演示简单，也让生产必须关闭 demo 并接真实身份。
- **实时推送可丢，持久通知不丢**：WS 只是体验层，持久消息与轮询兜底才是事实来源。
- **角色校验放在用例层，不只靠按钮隐藏**：前端隐藏按钮不是权限控制。

**验证与数字**

- 现行 `AuthModeIT`、`AuthRefreshIT`、`BackdoorDisabledIT`、`JwtRedisOutageIT` 分别覆盖双模式、刷新轮换、直传身份关闭与 Redis 故障下的 JWT 校验。
- 现行 `ArbitratorSeparationIT` 三条断言：仲裁员不能发布、不能抢单、不能裁决自己是当事人的争议。
- 本节没有可引用的性能数字；前端构建通过属于 P8/P10 的验证。

### P5：缓存与信用

**交付内容**

- 详情缓存：Cache Aside + 逻辑过期 + 互斥重建 + 空值缓存 + TTL 抖动；提交后删除 + 延迟双删；一致性抽样校验含负值缓存核对。
- Bloom 判否短路：未就绪 fail-open；发布登记 3 次退避重试；30 分钟全量校准；重建期间撤销 READY；1% 判否抽样审计。
- 信用分：30 天滑动窗口事件回放，结算 +2、超时未确认 -5、争议败诉 -8；抢单门槛 40；每日校准；校区排行榜。
- Redis 故障时 1 秒进程内详情副本，只用于展示降级，不参与资金与名额裁决。

**关键取舍**

- **缓存一致性只承诺“缩小窗口”**：双删不能消除“慢读在第二次删除之后回填”的窗口，只能降低概率；TTL 与校验 job 是最终兜底。
- **身份相关字段不进共享缓存**：`role/availableActions` 按请求计算，避免缓存串号。
- **布隆判否必须可回源**：判否短路的前提是索引可信；索引未就绪或重建期必须 fail-open，否则真实任务会被误判 404。
- **信用分与资金动作同事务**：结算成功与 +2 分没有中间态；事件消息只用于通知，不用于计分。

**验证与数字**

- 现行 `CacheDoubleDeleteControlIT`：发布登记 1 次双删，抢单再登记 1 次；第二次删除延迟落在 400–700 ms。
- 现行 `CacheStaleReaderWindowIT`：模拟慢读在提交与失效之后回填，缓存仍为 `PUBLISHED`、DB 已是 `LOCKED`，证明窗口真实存在。
- 当前镜像 JMeter S3：缓存关/开各 5,000 次详情读，`Com_select` 增量 **30,460 → 15,526（约 -49.0%）**；冷态 P99 **246 → 479 ms**，热态第三批 129 → 116 ms；90% 热 Key 5,000 次全部命中、P99 105 ms；正式读写混合 500 发布 + 4,500 读，5,000/5,000 成功，P99 1,193 ms，抽样差异 0（[JMeter 报告](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)）。

### P6：分片前置、游标与刷新令牌

**交付内容**

- `grab_record`、`escrow_order`、`errand_status_log` 补 `campus_id`，为同片路由准备。
- ShardingSphere JDBC 规则与取模算法放进 `peergrab-sharding-lab`，不进入运行包。
- 任务广场与钱包改游标分页：`created_at DESC, id DESC` 稳定排序；保留旧 `page/size` 兼容路径。
- JWT refresh token；信用分每日校准 job。

**关键取舍**

- **先补分片键语义，再接分片框架**：抢单唯一性依赖 `grab_record`、托管闭环依赖 `escrow_order`、状态时间线依赖 `errand_status_log`；这些表不带校区维度，分片后“同一任务内唯一”很难验证。
- **游标是增量兼容，不是一刀切**：旧前端与旧测试仍走 `page/size`，传 `cursor` 才返回 `{items,nextCursor}`。
- **分片实验不冒充生产能力**：运行链路仍是单库，不能因为 lab 里有规则就说“已分片”。

**验证与数字**

- 现行 `CursorPaginationIT` 覆盖游标翻页与兼容路径。
- 本地深分页对照（100,000 条任务、20,000 条跑腿历史、100,000 条钱包流水）：广场第 90,001 行 `OFFSET 90000` 约 **102 ms**，同位置 `(created_at,id)` 游标约 **0.6 ms**；钱包首屏旧索引全表 100,000 行 + 排序约 **26.8 ms**，新索引 20 行约 **0.5 ms**；跑腿历史覆盖索引仍保留回表与排序，未加入生产 DDL（[query-paging 报告](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)）。
- `peergrab-sharding-lab` 的规则/算法测试通过，但不属于运行链路验证。

### P7：热点限流与 S2 容量观察

**交付内容**

- `GrabRateLimiter` 抽象；Sentinel 热点参数限流与本地固定窗口两种实现，按 `errandId` 限流。
- 限流放在所有下游调用之前；默认单实例单任务每秒 500 次放行；`GrabPhaseMetrics` 记录读任务、信用、在途、名额预占、DB 事务、候选入队等阶段。
- S2 固定到达率/固定线程两种模型的压测资产与场景分工。

**关键取舍**

- **限流只保护下游，不裁决赢家**：谁抢中仍由 L3/L4 决定；限流拒绝是预期业务结果，不是系统错误。
- **默认参数来自压测，不是拍脑袋**：`per-second: 500` 的注释写明“S2 阶梯加压后定参”；但报告没有单独做“限流开/关”的消融，不能把 S2 数字全部归因于 Sentinel。
- **S2 只测稳态读路径**：抢单正确性由 S1 独立验证，不把尖峰数字混进吞吐。

**验证与数字**

- 4 vCPU ECS、生产并行、隔离栈带 CPU 配额：S2 固定到达率 **700 offered QPS × 60 秒**两轮均 42,000/42,000 HTTP 200；**720 QPS** 一轮 43,192 成功 + 8 无响应、重跑 43,200 全成功；**750 QPS** 44,980 成功 + 20 无响应，P99 1,991.2 ms；800 QPS 短档未通过。报告把实用上限记为约 700 QPS、拐点约 700–750 QPS（[4 vCPU 报告](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)）。
- 完整公网路径（Host Nginx → 前端 Nginx → App）：**450 QPS × 180 秒** 81,000/81,000 零错误，P99 169.4 ms；**500 QPS × 180 秒** 89,994/90,000，6 次无响应；525 QPS P99 331.1 ms；550 QPS P99 949.4 ms。报告结论是“450 QPS 是经 3 分钟复核的保守持续档位”，不是容量承诺。
- 这些数字是 P7 之后持续压测的结果，不能反过来证明“Sentinel 带来了 700 QPS”。

### P8：生产部署与上线

**交付内容**

- `docker-compose.yaml` + `docker-compose.full.yaml`（本机全栈）与 `docker-compose.prod.yaml`（生产）；Nginx 同源提供前端、`/api`、`/ws`。
- 生产 API 使用 JWT；只发布前端端口到宿主回环，MySQL/Redis/MQ/API 不暴露宿主端口；`/api/internal/` 在前端 Nginx 直接 404。
- 备份、独立恢复、迁移演练；全新卷跑 `init.sql`，已有卷只跑 `migrate-runtime.sql` / `migrate-query-indexes.sql`。

**关键取舍**

- **单 ECS 先上线，不先堆高可用**：演示定位下，单机成本最低；代价是中间件单点、无自动故障转移，文档必须如实写。
- **生产关闭 demo 登录**：演示口令与 9001 只用于本机/公开演示；生产必须接真实身份。
- **迁移不重跑 init**：`init.sql` 只用于全新卷；旧库必须显式执行迁移，避免“重建镜像就以为升级了”。
- **可观测先做指标，不做 tracing**：Prometheus 指标与告警能覆盖资金/异步关键信号；tracing、日志聚合、Alertmanager 明确列为边界。

**验证与数字**

- 2026-09-27 首次上线 `2370c45`：旧卷备份、隔离 MySQL 恢复、迁移演练后停写升级；隔离 MySQL/Redis 上 **214 项测试通过、0 跳过**；前端与后端生产包构建通过（[README](../../README.md)、[后端 README](../../peergrab-backend/README.md)）。
- 2026-09-28 部署优化版 `5ace500`：隔离 MySQL/Redis 上 **223 项测试、0 失败、0 错误、0 跳过**。
- 维护结束生产 7 个核心服务健康，公网 `/api/health` 返回 200；生产核心计数为任务 2、托管单 2、抢单 1、钱包账户 5、流水 9、钱包总额 110,000 分、资金 outbox 1、通知 3（[JMeter 报告](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)）。

### P9：压测体系与证据治理

**交付内容**

- 隔离栈工具链：`new_bench_env.py`、`preflight.py`、`seed_bench.py`、`collect_metrics.py`、`cleanup.sh`、`verify_fund.sql`。
- HTTP 压测统一到 JMeter 5.6.3：`bench/jmeter/{business,s2,s6}` 共 7 个现行 JMX；S1/S3/S4 由 `run.py` 驱动，S2 支持异机公网与本机 HTTPS，S6 由 JMeter 发详情读、Python 控制暂停。
- Java 客户端与探针：`SpikeLoadClient`、`CacheLoadClient`、`FundsHttpLoadClient`、`OpenLoopLoadClient`、`MixedWorkloadClient`、`S5TimelineProbe`、`DelayMessageProbe`。
- 报告只保留当前最终评测；2026-08/09/10 历史轮次与私有证据索引已清理，失败轮与有效轮的区分仍记录在当前最终报告中。

**关键取舍**

- **换工具不重标历史数字**：JMeter 结果与 Vegeta/Java/Python 结果分开归档，不计算跨工具增益。
- **隔离优先于方便**：只允许全新 `peergrab-bench-*` 项目和独立卷；`run_id` 不提供隔离；清理脚本按项目身份销毁，不按轮次删业务行。
- **失败轮公开**：600 RPS 的连接超时、Broker 暂停的 8 秒客户端超时、首个 Redis 故障轮被看门狗判无效，都保留在报告中。
- **公开摘要、私有原始证据**：JTL、JWT CSV、生产备份不入库；公开报告只写脱敏汇总与哈希。

**验证与数字**

- JMeter S2：500 目标 RPS × 180 秒 × 3 轮，实际开始 **269,608** 次、全部 HTTP 200，最差轮 P99 **255 ms**；600 目标 RPS 长档第二轮出现 **1 次连接超时**，按门禁停止第三轮。
- JMeter S1：2,000 线程同单抢 1 名额，成功 1、名额满 1,994、冲突 5、系统错误 0；P99 **8,735 ms**，请求开始跨度 **2,228 ms**，整批 8.869 秒。
- JMeter S4：200 单 / 32 线程短批次 **34.72 TPS**；S5（专用探针）：1,000 单同刻到期，MQ P99 **9.512 s**、扫描兜底 P99 **25.100 s**；S6（同镜像原工具轮）：Redis 暂停期间详情读 P95 **2,013.163 ms**，Broker 暂停时默认配置结算客户端 **8 秒超时**、应用侧 8.204 秒后返回 200 且数据库已提交。
- CI 的 `benchmark-assets` Job 断言 7 个 JMX 可解析，并校验 `generate_plans.py` 可重现四个业务计划。

### P10：三轮审计修复

**交付内容**

- 第一轮独立审计（历史记录，报告已清理）：H 7 项、M 20 项、L 6 类，共 33 条记录；28 条“已修复”、5 条“已缓解并标注边界”。
- 第二轮（§9.4）：登录限速表清理、重发/outbox 预算耗尽释放租约、校区列表空结果缓存、`AutoSettleBatchIT`、旧库升级路径、运行时启动、保留期 SQL 验证。
- 同轮补齐（§9.3）：可观测 overlay，Prometheus `127.0.0.1:29090`、Grafana `127.0.0.1:23000`，11 条告警规则。
- 第三轮（§10）：XFF 伪造绕过、跨轮幂等重放、开户锁序、worker 分账配置、自动结算冲突、递补写抓单记录、confirm/deliver 归属与幂等、消费者毒消息 ACK、`accountType` NULL、`page*size` 溢出、JWT 缓存上限、雪花回拨、佣金精度、退款/仲裁副作用、发布重放真实状态、`recon_diff` 保留、截止时间 NULL 修复、WS 1013、`crypto.randomUUID` 降级、bench 口令分离、文档口径。

**关键取舍**

- **修资金正确性优先于修体验**：H1/H2/H3/H5/H6/H7 先修；M2 共享钱包热点明确“已缓解并标注边界”，不做账务拓扑重构；自动结算 `CONFLICT` 登记 durable retry，不再当幂等成功。**历史口径**：P10 当期选择不动账务拓扑，2026-10 的 P11 已完成“每单托管户/佣金户”改造，本条不代表当前状态。
- **账户开通移出结算事务**：消除 wallet→escrow 与 escrow→wallet 的锁序环；抢单事务内仍在 CAS 后开通账户，因为此时锁序是 errand→wallet。
- **Bloom 全量校准每 30 分钟一次**：修复“已就绪但漏登记”，代价是周期性全量扫描；重建期间撤销 READY，读路径 fail-open，避免误杀。
- **保留证据与毒消息处置**：`recon_diff` 不再自动删除，`publish_request` 保留 30 天；消费者对不可恢复状态分类 ACK，避免无限重投。

**验证与数字**

- P10 当期的 README 口径：`mvn -Dpeergrab.it=true test` 合计 318 项、0 失败、0 错误、0 跳过，其中 80 项集成测试真实执行；另验证 API/Worker readiness、保留期 SQL、迁移脚本幂等性。P12 后的当前口径见进度快照。
- 第二轮记录为 **289 项、0 失败/0 跳过**；第一轮分析报告记录为 **267 项、1 跳过（73 项 IT）**；更早的 2026-09-25 冒烟为 141 项、2026-09-27 上线为 214 项、2026-09-28 为 223 项。这些是不同时间点的快照，不是互相矛盾。
- 旧库升级路径：用改动前 `init.sql` 建库 → 执行两个迁移脚本 → 全量 289 项测试通过，校验 `transfer_count`、9001 账户、5 个新索引。
- 代码基线 `c73389e`（含 P11 `9a8159d`）**没有在 README 中声明已部署**；生产仍记录为 `5ace500`。

### P11：2026-10 每单托管户/佣金户

> P11 已提交为 `9a8159d`（2026-10-22）；2026-11-04 已在隔离栈复验当前 HEAD 的 12 并发/200 线程/500 任务正确性，并完成 S4 多跑腿与自动结算评测，详见[最终评测](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)。

**交付内容**

- 账户拓扑：`wallet_account` 的 `ESCROW`/`COMMISSION` 从“全局共享两行”改为“每任务一对”，`owner_id=errandId`；`WalletRepository` 新增 `ensureAccount(ownerId, type)`（ODKU 幂等，`ensureUserAccount` 委托它），`docker/init.sql` 删除固定 `-1`/`-2` 系统户种子。
- 发布：`PublishErrandService.publish` 在同一事务内 `ensureAccount(errandId, ESCROW/COMMISSION)` 后过账；发单人 USER 账户只做存在性校验，不再在发布路径开户。
- 结算/退款/仲裁/批量：`SettleErrandService`（在线单笔 `settle` 与离线 `settleAutoBatch`）、`RefundErrandService`、`ArbitrateSettleStep` 一律按 `(errandId, ESCROW/COMMISSION)` 查本任务账户，移除固定常量与 `accountOrFallback` 兼容兜底；批量页事务一次锁本页各任务账户。
- 迁移与决策记录：新增 `docker/migrate-wallet-per-errand.sql`，为在途 `HELD` 任务建每单账户并搬迁托管余额（`wallet-migrate:{errandId}` 两腿流水），旧 `-1`/`-2` 行保留为历史；设计决策见 [账户拓扑 ADR](../architecture/wallet-account-topology.md)。

**关键取舍**

- **用“每单账户”换掉少数热点行**：旧模型所有资金终态都锁 `ESCROW(-1)`/`COMMISSION(-2)` 两行，是账务侧的全局串行点；新模型把系统账户维度从 2 行变成“任务数 × 2 行”，跨任务的系统户写竞争消失。代价是账户行随任务线性增长、对账对象从少数系统户变成全部每单账户。
- **旧共享户不删、迁移只做一次余额搬迁**：回滚靠恢复迁移前备份，不做反向脚本；旧行保留让历史流水仍可解释。迁移必须在停写窗口执行，且新版本尚未发布新任务。
- **在线/离线结账路径仍分离**：在线确认走单笔 `settle`；worker 自动结算走页级 `settleAutoBatch`。批量冲突整页回滚、由单笔幂等重放，三道闸门与过账规则不变。
- **未做按账户 ID 分片/多库**：当前单 MySQL，拆库会把资金一致性变成跨库问题，超出本项目边界（ADR 中记录为不做项）。

**验证与数字**

- 代码可核对点（`9a8159d`）：运行代码不再有 `ESCROW_ACCOUNT_OWNER`/`COMMISSION_ACCOUNT_OWNER` 常量；`init.sql` 无固定系统户种子；发布/结算/退款/仲裁按 `errandId` 查账户。
- 迁移脚本的幂等与预检查（共享 `-1` 户 `available = SUM(候选 HELD amount)`、重复执行 no-op）已在本机旧共享户 fixture 上手工演练：2 个 HELD 单迁移成功，第二次执行 no-op，迁移后 L1 借贷差为 0、系统户 L2 快照差为 0；该演练未纳入自动化 IT。
- 单测/IT 已适配每单账户；2026-11-04 隔离 bench 多跑腿方案 500/64 观测 **387.7 TPS、P99 254.7ms**（短批次，不是稳态容量）。P3/P9 记录的 32–39 TPS 是共享系统户时期口径，不能当新模型收益证据。
- 测试计数以 README 最终口径为准，本节不新造数字。

### P12：2026-10 持久幂等抢单请求（grab-request v2）

**交付内容**

- 新增 `grab_request` 表：requestId 唯一作用域、payload hash、expectedRound/baseVersion、
  reservation token 与 30s 租约、持久结果列；新库在 `init.sql`、旧库用 `migrate-grab-request-v2.sql` 建表。
- 新增 `POST /api/errands/{id}/grab-v2`（Header `X-Request-Id`，Body `expectedRound`）与
  `GET /api/errands/{id}/grab-requests/{requestId}`：200/202/409/429/503 语义，终态可重放。
- 应用层 `GrabRequestService` 复用既有 `GrabErrandService`（四层防护/DB CAS/候选队列/超时消息不变），
  在其外层做登记、租约、终态写回；`GrabCommitSideEffects` 统一补跑超时消息/缓存失效/实时通知。
- Worker 新增 `GrabRequestRecoveryJob`：扫描租约过期的 PROCESSING，按 `grab_record` 复核收敛为
  SUCCEEDED（补副作用）或 EXPIRED（清理任务仍 PUBLISHED 时的陈旧 Redis 快照）。
- v1 `/grab` 保留，可灰度回滚；配置项见 [config-reference](../architecture/config-reference.md)。

**关键取舍**

- **数据库是请求事实，Redis 仍是提示**：没有引入新的分布式事务；Redis 预占、DB CAS 与唯一索引的角色不变。
- **同步执行 + 202 兜底**：首次请求通常同步返回确定结果；只有结果未知（租约内未完成/崩溃/并发重放）才返回 202，避免把抢单变成纯异步任务。
- **不新增 repair-task 表**：恢复只做“请求收敛 + 丢弃陈旧快照”两个动作，足以保证正确性；复杂补偿等真正需要时再加。
- **429/503 语义收紧**：确定失败也持久化，客户端应换新 requestId，不再复用旧 ID；这与 v1 的宽松重试不同，需前端同步。

**验证**

- 新增 `GrabRequestServiceTest`、`GrabRequestStepTest` 与 `GrabRequestV2IT`；IT 需隔离 MySQL/Redis，覆盖
  同 ID 单事实、换轮次冲突、失败重放、提交恢复、过期回收。
- 压测沿用 S1/S2/S4；故障注入计划：在 Redis 预占后/DB 提交后强杀 API，验证恢复扫描收敛。
- 2026-10-28 隔离 MySQL/Redis 全量运行：`mvn -B -ntp -Dpeergrab.it=true test` 合计 **332 项、0 失败、0 错误、0 跳过，其中 85 项 IT 真实执行**（32 个 IT 报表文件）；迁移脚本 `migrate-grab-request-v2.sql` 已在旧库上执行并验证幂等。

### P13：2026-10 边缘加固（跑腿双桶与内部端点凭证）

**交付内容**

- 新增 `RunnerRateLimiter` 与 `RedisRunnerRateLimiterAdapter`：跨任务桶（2/s，burst 4）、
  单任务桶（0.5/s，burst 2）、查询桶（5/s，burst 10），统一 Lua 令牌桶、Redis TIME 高水位、
  查询另带本机恢复预算；`GrabRequestService` 的 grab/query 在持久请求登记前接入。
- 新增 `InternalAuthInterceptor`：`/api/internal/**` 在仲裁员 Bearer 之外可要求
  `X-Internal-Token`（`peergrab.auth.internal-token`，非空必须 ≥32 字节，空=不启用），
  常量时间比较；失败计 `peergrab.internal.auth{outcome=rejected}`。
- 配置、测试与文档：`edge-hardening.md`、config-reference、invariants 口径说明；
  `RunnerRateLimitIT`、`InternalAuthInterceptorTest` 与 `GrabRequestServiceTest` 限流分支。

**关键取舍**

- **不新增网关进程**：限流与内部凭证并入 API 层，保持单 ECS + Nginx 部署不变；
  网关级路由/IP 预算留给后续真正需要多服务边缘时再做。
- **Redis 故障返回 503 而不是放行**：入口宁可短暂不可用，也不能把限流失效当成额度充足；
  查询单独保留本机恢复预算，避免 202 请求永远拿不到结果。
- **v1 入口不接入预算**：保留 `/grab` 的原始行为用于回滚；正式切换后删除 v1，避免两套入口不同限流语义。
- **内部凭证是可选第二道**：空配置保持本地/CI/历史压测客户端兼容；生产必须配置并同时依赖 Nginx 404。

**验证**

- `RunnerRateLimitIT`：跨任务桶共享、单任务桶独立、查询桶独立、Retry-After > 0（真实 Redis）。
- `InternalAuthInterceptorTest`：未配置/正确/错误/短 token 启动失败。
- 2026-10-28 隔离 MySQL/Redis 全量运行：`mvn -B -ntp -Dpeergrab.it=true test` 合计 **342 项、0 失败、0 错误、0 跳过，其中 88 项 IT 真实执行**；交付前审查补强后最终为 **350 项、0 失败、0 错误、0 跳过，其中 93 项 IT 真实执行（34 个 IT 报表文件）**。
- 真实栈联调（独立库 `peer_grab_live` + 独立 Redis DB）：`bench/scripts/verify_grab_v2_live.py` 8 步全过；前端 `live_api_smoke.py` 对同一 API 11/11 通过，证明 v2 幂等/限流在真实 HTTP 链路上的契约成立。

### P14：2026-11 企业化增强（已提交并部署验证）

> 状态：`feature/enterprise-hardening` 已提交并部署到 ECS 验证；schema 由 Flyway V1–V10 管理，全量测试 **465 项/42 IT/0 失败**，2026-11-06 完成 VPC 跨机 S2/S4/S5/S6 复测。本节记录已落地代码与取舍。

**交付内容**

- **schema 版本化**：Flyway V1 基线（原 23 张表）+ V2–V10 增量（17 张新表；V10 补建旧卷 grab_request）；`docker/init.sql` 改为由 `scripts/generate_init_sql.py` 从 V1 生成，`scripts/generate_init_sql.py --check` 进 CI。旧 `docker/migrate-*.sql` 降级为历史脚本。
- **身份/RBAC/学生认证**：`app_user`/`user_credential`/`user_role`/`student_verification`/`stored_file`；BCrypt、自助注册、`USER`/`ARBITRATOR`/`ADMIN` 职责分离、学生认证人工审核、GPS 半径校验；抢单要求认证 `APPROVED`。
- **争议与仲裁**：`dispute_case`/`dispute_evidence`/`arbitration_record`；证据文件上传、`RUNNER`/`PUBLISHER`/`SPLIT` 三种裁决，SPLIT 按比例分账且金额守恒。
- **评价与信用**：`review`（一人一任务一评），好评/差评写 `credit_event`（`biz_no=review:{reviewId}`），评分聚合与评价同事务。
- **计价**：`campus_building`/`pricing_rule` + Haversine 距离/楼层报价；`errand` 增加取送楼栋、楼层、距离、报价快照，发布必须用服务端报价托管。
- **模拟支付**：`MockPaymentGatewayAdapter` + `recharge_order`/`withdraw_request`/`wallet_hold` + `PLATFORM(owner_id=0)` 运营户；充值/提现幂等、提现冻结、待审超时过期。
- **候选队列**：DB 权威 `candidate_offer`（`FOR UPDATE SKIP LOCKED` + 租约），Redis ZSET 降为可选加速（`candidate.store=redis`）。
- **账户归档**：`wallet_account_archive` + `AccountArchiveJob`，终态任务零余额账户迁移，控制 `wallet_account` 行数。
- **可观测与限流**：Micrometer Tracing + Brave + Zipkin（默认关闭，MQ 头传播）；Sentinel 单机热点限流退役，改为跨副本 Redis 令牌桶（`errand-rate-limit.lua`，Redis 故障降级本机固定窗口）。
- **运行口径**：`docker-compose.tune.yaml`（生产 tune：Hikari50/Tomcat400/Redis100ms/settle 1s+500）与 `docker-compose.scan-only.yaml`（关 MQ，验证扫描兜底）；配置新增 identity/files/review/pricing/payment/candidate/tracing 等段。

**关键取舍**

- **企业能力按 `Enterprise-aligned` 落地**：支付/文件/实名都走端口 + mock/本地适配器，真实通道只替换适配器、不改用例（分级见 [decision-register](../architecture/decision-register.md)）。
- **身份真值进库而不是继续“无用户表”**：换来 RBAC/学生认证/评价聚合，代价是登录与会话查询多了一次 MySQL 读；JWT 仍以会话表为撤销真值。
- **候选队列改成 DB 权威**：换来可审计、可恢复、不依赖 Redis 存活；代价是领取走 `SKIP LOCKED` 与租约，Redis 只当加速。
- **限流从 Sentinel 换成 Redis 令牌桶**：单机阈值×副本数的放大问题消失，代价是限流本身依赖 Redis（故障降级本机、精度下降）。
- **Flyway 只前滚**：旧卷 baseline 到 V1 再跑 V2+，不做 down migration；回滚靠备份恢复 + 旧应用兼容新 schema。

**验证与边界**

- 新增/更新 IT：`IdentityIT`、`RegisterIT`、`StudentVerificationIT`、`ReviewCreditIT`、`DisputeArbitrationIT`、`PricingPublishIT`、`FileAuthIT`、`FlywayMigrationIT`；单测覆盖 `ArbitrationSplitCalculator`、`PricingCalculator`、`PaymentServicesTest`、`JdbcAccountArchiveRepositoryTest`、`AccountArchiveJobTest` 等。
- **已做有限复测**：2026-11-06 VPC 跨机 S2/S4/S5/S6 + S1；企业化增强后全量口径为 **465 项/42 个 IT 报表/0 失败**（2026-11-06）；350 项/93 IT 是 P13（2026-10-28）旧测试集口径。
- 边界：真实支付/银行存管/KYC/OSS/短信未接；无生产级 tracing 后端；高可用/分片/微服务仍不做。

## 5. 基础设施替换指引

### 5.1 装配方式

项目没有集中式 `@Configuration` 手工 `new` 所有适配器。装配靠两件事：

1. **组件扫描**：API 的 `PeerGrabApplication` 位于 `com.peergrab`，默认扫描 `com.peergrab.**`；Worker 的 `WorkerApplication` 显式扫描 `com.peergrab.worker`、`com.peergrab.application`、`com.peergrab.infrastructure`，**不扫描 presentation**（所以 Worker 不装配 WebSocket）。
2. **条件装配**：适配器用 `@ConditionalOnProperty` 按配置二选一；`@Primary` 只用于抢单限流适配器（当前是 `RedisGrabRateLimiterAdapter`）。

因此“替换基础设施”不是改用例，而是：**在 domain 找到/补端口 → 在 infrastructure 写适配器 → 用配置或条件选中 → 跑 ArchUnit 与对应 IT**。`application`/`domain` 不需要改。

### 5.2 端口 → 适配器 → 装配位置

| 能力 | 端口（domain） | 现行适配器 | 选择方式 | 装配位置 |
| --- | --- | --- | --- | --- |
| 鉴权 | `auth/ports/AuthTokenProvider` | `RedisAuthAdapter` / `JwtAuthAdapter` | `peergrab.auth.mode=session`（默认）/`jwt` | infrastructure 组件扫描；生产 compose 设 `PEERGRAB_AUTH_MODE=jwt` |
| 刷新令牌 | `auth/ports/RefreshTokenProvider` | `JwtAuthAdapter`（`RefreshTokenProvider extends AuthTokenProvider`） | 仅 `peergrab.auth.mode=jwt` | infrastructure 组件扫描 |
| 延迟消息 | `errand/ports/DelayMessageSender` | `RocketMqDelayMessageAdapter` / `NoopDelayMessageAdapter` | `peergrab.mq.enabled=true/false` | infrastructure 组件扫描 |
| 缓存失效延迟 | `errand/ports/CacheEvictionScheduler` | `RocketMqCacheEvictAdapter` / `NoopCacheEvictAdapter` | 同上 | infrastructure 组件扫描 |
| 详情缓存 | `errand/ports/ErrandCache` | `RedisErrandCacheAdapter` / `NoopErrandCacheAdapter` | `peergrab.cache.enabled=true/false` | infrastructure 组件扫描 |
| 名额槽位 | `grab/ports/GrabSlotStore` | `RedisGrabSlotAdapter` | 无开关；Redis 异常时用例降级到 DB CAS | infrastructure 组件扫描 |
| 候选队列 | `grab/ports/CandidateQueue` | `RedisCandidateQueueAdapter` | 无开关 | infrastructure 组件扫描 |
| 抢单限流 | `grab/ports/GrabRateLimiter` | `RedisGrabRateLimiterAdapter`（跨副本令牌桶）/ `LocalGrabRateLimiterAdapter`（降级） | 默认 Redis；Redis 不可用降级本机固定窗口 | infrastructure 组件扫描；Redis 适配器加 `@Primary` |
| 实时通知 | `notify/ports/RealtimeNotifier` | `RealtimePushService`（API）/ `RedisFanoutRealtimeNotifier`（Worker） | `peergrab.ws.enabled=true/false` | presentation / infrastructure 组件扫描 |
| 信用排行 | `credit/ports/CreditRankingStore` | `RedisCreditRankingAdapter` | 无开关 | infrastructure 组件扫描 |
| 任务仓储/查询 | `errand/ports/ErrandRepository`、`ErrandQueryRepository` | `JdbcErrandRepository`、`JdbcErrandQueryAdapter` | 无开关 | infrastructure 组件扫描 |
| 发布幂等 | `errand/ports/PublishRequestRepository` | `JdbcPublishRequestRepository` | 无开关 | infrastructure 组件扫描 |
| 本地消息 | `errand/ports/LocalMessageRepository` | `JdbcLocalMessageRepository` | 无开关 | infrastructure 组件扫描 |
| 跑腿额度 | `errand/ports/RunnerQuotaRepository` | `RunnerQuotaRepository` | 无开关 | infrastructure 组件扫描 |
| 钱包/钱包查询 | `wallet/ports/WalletRepository`、`WalletQueryRepository` | `JdbcWalletRepository`、`JdbcWalletQueryAdapter` | 无开关 | infrastructure 组件扫描 |
| 资金审计/事件 | `wallet/ports/FundAuditRepository`、`FundEventOutboxWriter` | `JdbcFundAuditAdapter`、`JdbcFundEventOutboxWriter` | 无开关 | infrastructure 组件扫描 |
| 对账 | `recon/ports/ReconRepository` | `JdbcReconRepository` | 无开关 | infrastructure 组件扫描 |
| 缓存差异 | `errand/ports/SyncDiffRepository` | `JdbcSyncDiffRepository` | 无开关 | infrastructure 组件扫描 |

### 5.3 换实现时的检查清单

1. 端口是否在 `peergrab-domain` 的 `ports` 包？ArchUnit 会检查端口位置。
2. 新适配器是否只依赖 domain 端口与基础设施库？不要在适配器里反向依赖 application 用例。
3. 条件是否互斥？`mq.enabled` 为 false 时 `Noop` 的 `matchIfMissing=true` 会接管；两个实现同时被扫描会启动失败。
4. Worker 是否需要这个适配器？Worker 不扫描 presentation；WebSocket 相关实现只在 API 生效。
5. 是否补了对应 IT？至少覆盖“正常路径 + 外部依赖失败降级 + 幂等重放”。
6. 是否改了 `SharedConfigConsistencyTest` 的共享键？API/Worker 的同名配置必须同值，否则会静默漂移。

## 6. 踩坑档案（18 条）

> 记录格式：**现象 → 根因 → 修法 → 教训（含哪层测试/门禁没抓住）**。素材来自分析报告 §4、§9、§10 与源码；同类项已合并，按“对后续维护最有复用价值”选 18 条，不追求覆盖全部 M/L 项。未单列的修复见 §9/§10，例如业务结果 UI 语义（M8）、递补/回退推送（M10）、钱包流水归属（M11）、JWT 缓存（M13）、数据生命周期（M14）、死状态清理（M15）、批量结算副作用（M16）、限流器清理（M18）、WS 防护（M19）、前端 token 卫生（M20），以及第三轮的 confirm 归属、deliver 幂等、自动结算消费者 ACK、WS 1013、JWT 缓存上限等。

### 1. 仲裁员可以先抢单、再裁决自己的争议
- **现象**：9001 能被前端引导抢单，成为任务跑腿；随后对涉及自己的争议做裁决，资金去向由当事人自己决定。
- **根因与修法**：只校验 `operatorId == arbitratorId`，没有“仲裁员不得为发单人/当前跑腿”的校验；`ErrandActionResolver` 给仲裁员下发 `GRAB`，`GrabErrandService` 也不限制角色。 新增 `ActorRolePolicy`，发布与抢单入口拒绝仲裁员；`ArbitrateErrandService` 二次校验仲裁员不是当事人；`availableActions` 不再给仲裁员 `GRAB`；补 `ArbitratorSeparationIT`。
- **教训**：权限不能只靠“按钮不显示”。当时没有一条“仲裁员走完整交易生命周期”的集成测试，角色矩阵也没有被当成一等测试对象。

### 2. 无钱包账户的身份抢单后，结算必然中毒
- **现象**：9001 抢单、确认、取货、送达都成功；发单人确认或自动结算时找不到 9001 的钱包账户，抛 `NoSuchElementException`，接口 500；自动结算消费者反复重试，任务卡在 `DELIVERED`、托管资金 `HELD`。
- **根因与修法**：`init.sql` 只给 1001/2001/2002 建了 USER 账户；结算用 `accountOrFallback(...).orElseThrow()`；抢单前没有账户存在性校验。 `WalletRepository.ensureUserAccount` 幂等开通；抢单事务内 CAS 成功后开通；结算/退款/仲裁前也开通；迁移补 9001 零余额账户。第三轮又把结算/退款/仲裁的开户移到事务外，发布侧只做存在性校验，消除 wallet→escrow 与 escrow→wallet 的锁序环；补 `SettlementAccountAutoProvisionIT`。
- **教训**：种子数据假设“所有身份都有钱包”，但演示身份是配置出来的，不在种子清单里。测试只覆盖 1001/2001 的正常生命周期，没有覆盖“特权身份也能被 UI 引导抢单”的异常路径；锁序也没有专门的并发测试。

### 3. 仲裁 favor 宽松解析，非法值默认判给跑腿
- **现象**：`favor=null`、空串、`"PUBLISHER "` 拼写错误都会落到 `RUNNER` 分支，直接决定托管资金去向；请求体为 null 还会 NPE→500。
- **根因与修法**：控制器写的是 `"PUBLISHER".equalsIgnoreCase(req.favor()) ? PUBLISHER : RUNNER`，把“非 PUBLISHER”当成“支持跑腿”；非法参数也没有统一异常映射。 `ArbitrationFavor.fromWire` 严格解析 `RUNNER/PUBLISHER`，null、空串、其他值抛 `INVALID_ARGUMENT`；`GlobalExceptionHandler` 把 `IllegalArgumentException` 映射为 `INVALID_ARGUMENT`。
- **教训**：资金动作的线上字符串必须在领域边界收敛，不能“默认给一方”。当时没有枚举 wire 格式测试，也没有 null body 测试；`default` 分支在资金场景是危险信号。

### 4. Bloom 判否短路的安全网与注释/README 不符
- **现象**：注释说 `BloomRebuildJob` “每 5 分钟整体校准”，实际只在 `existenceIndexReady()==false` 时重建；发布后 Redis 抖动导致 Bloom 登记失败时，真实任务可能在一段时间内被详情请求判 404。
- **根因与修法**：把“未就绪重建”误当成“周期全量校准”；发布 afterCommit 的 `registerExisting` 失败只 warn；布隆只加不减，漏登记不会自愈。 发布登记 3 次退避重试；新增 `periodicRefresh` 每 30 分钟全量校准；重建期间撤销 READY，读路径 fail-open；1% 判否抽样审计；补冷启动/故障测试。
- **教训**：注释和 README 把安全网写成了事实，但没有任何测试验证“Redis 丢 key 后真实任务仍可读”。这类“文档承诺 > 实现”的问题，靠读代码才能发现；门禁应至少有一个“外部索引丢失”的 IT。

### 5. Broker 长故障时 MQ 发送占满调度池，outbox 还空占租约
- **现象**：`LocalMessageRetryJob` 与 `FundEventOutboxJob` 都跑在 fast 池（3 线程），逐条同步 `producer.send`；Broker 黑洞时单轮可阻塞十几分钟，与超时/自动结算扫描争线程。预算耗尽后，未处理消息仍被 120 秒租约占住。
- **根因与修法**：MQ 发送与兜底扫描共用调度池；`DelayMessageSender.available()` 在 Rocket 适配器里默认 true，重试任务不会提前退出；领取 100 条后只处理了少量就退出，剩余租约没释放。 新增 `mqSendScheduler`（默认 2 线程）；单轮预算 10 秒；`RocketMqDelayMessageAdapter.available()` 失败冷却 5 秒；预算结束/异常时逐条 `releaseClaim`；补单测。
- **教训**：S6 只验证了“资金最终正确”，没有断言“Broker 故障时兜底扫描仍在推进”。故障注入如果不看调度器指标，就会漏掉“正确但慢到不可用”的退化。

### 6. 容器时区缺失，对账/信用校准落在业务高峰
- **现象**：`ReconciliationJob` cron 写 `0 0 2 * * ?`、`CreditCalibrationJob` 写 `0 0 3 * * ?`，文档说“凌晨”；容器 JVM 默认 UTC，实际在北京时间 10:00/11:00 执行，对账的全表扫描落在业务时段。
- **根因与修法**：compose 没设 `TZ`，cron 按 JVM 默认时区解释；部署检查只看健康，没人核对“任务实际几点跑”。 `docker-compose.full.yaml`/`prod.yaml` 的 app/worker 设 `TZ=Asia/Shanghai`；CI 增加 compose 断言，检查 `TZ` 与 Redis `allkeys-lru`。
- **教训**：cron 正确性没有被测试；`config-reference.md` 也只能提醒“按容器 TZ 解释”。部署门禁必须把“运行时语义”纳入，而不只是 `config --quiet`。

### 7. 延迟消息 Topic 配置没接线：发到 A、订阅 B
- **现象**：发送端用 `DelayTaskPolicy.TOPIC_*` 常量，消费端读 `${peergrab.mq.topic.*}`；运维改配置后主通道静默失效，只剩扫描兜底。
- **根因与修法**：配置项写进了 yaml，但没有真正驱动发送端；生产者和消费者各有一套“真相”。 四个 Topic 配置同时驱动发送端与消费端：`TimeoutTransferStep`、`DeliverErrandService`、`RocketMqCacheEvictAdapter`、`FundEventOutboxJob` 都读配置；`SharedConfigConsistencyTest` 要求 API/Worker 同名键同值。
- **教训**：配置键“存在”不等于“生效”。当时没有 producer/consumer 契约测试；CI 的 MQ contract 只验证资金 Topic，不覆盖四个延迟 Topic。

### 8. 递补轮次只增不减，达到上限后候选永久失效
- **现象**：`round` 只在 transfer/revert 自增、从不重置；达到 `maxTransferRounds=5` 后，每次确认超时都直接回退，不再尝试候选队列；“让所有人重新抢”的语义走样。
- **根因与修法**：把“任务生命周期轮次”与“连续递补次数”混为一个字段；回退没有归零。 新增 `errand.transfer_count` 记录连续递补，回退时归零；达到上限回退重开；迁移补列；`TimeoutTransferIT.max_rounds_reached_triggers_revert` 覆盖。
- **教训**：测试只验证“单次流转对不对”，没有验证“流转会不会没完没了/永久失效”。生命周期类缺陷要靠多轮测试与运行日志，不是单轮断言。

### 9. 共享 ESCROW/COMMISSION 行锁压制结算吞吐
- **现象**：所有结算都锁同一对系统钱包行；200 单 / 32 线程短批次只有 **34.72 TPS**（原工具 39.52/36.09），P99 秒级；批量结算锁持有更久。
- **根因与修法**：账务模型固定使用共享 `ESCROW(-1)`/`COMMISSION(-2)` 账户；Hikari 扩容、加线程都无法突破两个数据库行锁串行点。 已做低风险优化——批量 owner 查询、按主键排序的 `IN (... ) ORDER BY id FOR UPDATE`、页内单事务批量过账、自动结算多页扫描；**未做**影子账户/缓冲记账/每任务托管账户，明确标注为容量边界。
- **教训**：压测正确指出了瓶颈，但“TPS 低”不是 bug，是账务拓扑的代价。没有跨多轮、真实用户分布的收益证据，就不应贸然改账本模型；这条边界必须和性能数字一起披露。
- **后续（2026-10）**：P11 已把共享 `ESCROW`/`COMMISSION` 改为每单托管户/佣金户，本条的“当前边界”不再成立；现象、根因与历史数字保留为决策记录。

### 10. Redis 预占后进程崩溃，残留锁人；回退又不重建名额键
- **现象**：Lua 预占成功、DB 落库前进程崩溃，`grabbed` 集合 TTL 跟随 slot key（7 天），该跑腿重试被 `SISMEMBER` 判为 `ALREADY_GRABBED`，最长 7 天无法再抢该单；任务回退 `PUBLISHED` 后只 delete 名额键，二次开放的热点任务后续全部走 `SLOT_MISSING`→DB CAS，失去 Redis 削峰。
- **根因与修法**：补偿依赖应用层 `rollback`，崩溃路径没有执行；回退只删不建。 DB 仍为 `PUBLISHED` 时对 `ALREADY_GRABBED`/`GRAB_CONFLICT` 清理陈旧 `grabbed`/idem 快照（有 pending 预占时不动）；回退提交后 `initSlot` 重建名额键；补对应 IT。
- **教训**：补偿测试只覆盖“Lua 成功、DB 失败”的正常异常，没有覆盖“进程在两步之间死掉”。这类缺陷只能靠故障注入或崩溃窗口分析发现。

### 11. 前端抢单不带幂等键，非安全上下文还没有 `crypto.randomUUID`
- **现象**：前端 `api.grab` 不传 `X-Request-Id`，服务端每次生成新 UUID，与 README“重试须复用同一 requestId”的契约不一致；HTTP/IP 直连 demo 时 `crypto.randomUUID` 为 undefined，直接 TypeError。
- **根因与修法**：幂等键被当成“后端能力”，前端没有生成与复用；浏览器 API 可用性假设了安全上下文。 新增 `utils/requestId.ts`，优先 `crypto.randomUUID`，否则时间戳 + 随机串降级；抢单携带 `X-Request-Id`，网络失败重试复用，收到业务响应后清理。
- **教训**：README 的契约没有前端测试兜底；`npm run build` 不会发现运行时的浏览器 API 缺失。跨端契约要有端到端或浏览器冒烟。

### 12. 雪花时钟回拨：先直接拒绝，后变成持锁忙等
- **现象**：NTP 小幅回拨会让 `nextId` 直接抛异常，发布/抢单/结算瞬时 500；第一次修复允许 100ms 内等待，但等待是纯忙等，持锁空转。
- **根因与修法**：对时钟回拨零容忍；等待逻辑没有退避与上限。 允许 100ms 内小幅回拨，`waitNextMillis` 先 `Thread.onSpinWait()`，超过 64 次后 `parkNanos(100µs)`，并设等待上限；配合 MySQL 节点租约与持久时间栅栏，租约丢失可配置关进程。
- **教训**：没有时钟注入测试，也没有 NTP 回拨演练；“时间”被当成环境常量，而不是可故障的依赖。

### 13. 登录限速被伪造 `X-Forwarded-For` 绕过
- **现象**：限速按 `X-Forwarded-For` 的第一个 hop 计数；攻击者每次伪造不同头，就能无限尝试登录。
- **根因与修法**：无条件信任转发头，没有区分可信代理与公网直连。 只对 loopback/私网可信代理解析转发头；从右往左取第一个非可信 hop；公网直连只用 `remoteAddr`；补伪造头单测。
- **教训**：安全属性没有集成测试；限速的单测只验证计数，没有验证“身份维度不可伪造”。任何来自请求头的安全维度都要先问“谁可以写这个头”。

### 14. 抢单幂等重放跨轮次误报“已抢中”
- **现象**：任务回退/递补后 round 自增，旧轮次的 `requestId` 记录仍能命中 `findGrabbedByRequestId`，把旧成功结果回放给当前轮，前端显示“已抢中”。
- **根因与修法**：幂等查询只按 `errandId + requestId`，没有带 round；幂等键的作用域少了一个生命周期维度。 `findGrabbedByRequestId(campusId, errandId, requestId, round)` 带 round；应用层再校验 `record.round() == round` 与 `runnerId`；补跨轮重放单测。
- **教训**：幂等测试只覆盖“同一轮重复提交”，没有覆盖“回退/递补后重放”。幂等键的语义必须和状态机轮次一起定义。

### 15. `page * size` 整型溢出，负 OFFSET 导致 500
- **现象**：大页码时 `page * size` 先按 `int` 计算溢出为负数，SQL `OFFSET` 变负，查询报错/接口 500。
- **根因与修法**：分页参数是 `int`，乘法没有提升为 `long`。 三个查询适配器与通知查询统一 `(long) page * size`；保留参数上界 clamp 为后续产品决策。
- **教训**：分页测试只覆盖正常页，没有边界值（大页码、超大 size）。参数校验不能只做“非空/正数”，还要做溢出与上界。

### 16. `recon_diff` 被保留期任务误删，审计证据丢失
- **现象**：`DataRetentionJob` 把 `recon_diff` 当普通差异表按保留期删除；对账差异是“有差异即 bug”的审计证据，删掉后无法追查。
- **根因与修法**：把所有“差异/日志表”都归入可清理派生数据，没有区分审计事实与可重建投影。 `recon_diff` 不再自动删除，保留到人工确认处理完毕；`publish_request` 默认保留 30 天并在文档标注幂等窗口。
- **教训**：保留期测试只断言“旧数据被删”，没有断言“受保护数据必须保留”。数据生命周期测试需要正向与反向两类断言。

### 17. 佣金 `Math.floor(double)` 在 0.29 等费率上少 1 分
- **现象**：`Math.floor(totalCents * commissionRate)` 在二进制浮点表示偏小的费率上会少 1 分，破坏“跑腿 + 佣金 == 托管”的恒等。
- **根因与修法**：金额用 `long` 分，但费率乘法退化为 `double`；`0.29` 不能精确表示。 改为 `BigDecimal.valueOf(totalCents).multiply(BigDecimal.valueOf(rate)).setScale(0, RoundingMode.DOWN)`；余数归跑腿。
- **教训**：仓库内可见的结算测试配置基本是 `0.05`，没有覆盖 `0.29` 这类边界费率。金额计算的测试参数要覆盖“二进制不友好”的费率，而不只是常见值。

### 18. 截止时间为 NULL 的任务永不扫描，资金静默冻结
- **现象**：`confirm_deadline_at`/`auto_settle_deadline_at` 为 NULL 的 `LOCKED`/`DELIVERED` 任务永远不会被超时扫描或自动结算扫描捞到；托管资金一直 `HELD`，对账也发现不了“该结算但没结算”。
- **根因与修法**：新增时间列时没有数据回填路径；扫描 SQL 只按时间比较，NULL 天然不匹配；readiness 只看进程与中间件，不看业务截止时间完整性。 新增 `ErrandDeadlineRepairJob`，按 `locked_at/delivered_at + 配置时限` 回填；仍无法修复的行打 ERROR 日志提示人工排查；迁移回填历史正常数据。
- **教训**：schema 迁移只验证“列存在/索引存在”，没有验证“旧数据被修复”；健康检查没有业务不变量探针。数据修复任务应和迁移一起交付。

### 19. 手工迁移脚本越积越多，与 init.sql 漂移
- **现象**：`init.sql` 与 `migrate-*.sql` 双轨维护；新环境跑 init、旧卷跑手工迁移，两者 schema 容易不一致，且迁移顺序靠文档口口相传。
- **根因与修法**：没有 schema 版本管理，迁移是“补丁文件”而不是可执行版本。引入 Flyway：V1 是不可变基线，`init.sql` 由 V1 生成；旧卷 `baseline-on-migrate` 到 V1 再执行 V2+；`generate_init_sql.py --check` 进 CI，`FlywayMigrationIT` 验证升级路径。
- **教训**：schema 是长期资产，版本化要早于“第二个环境”出现；生成的 init.sql 必须由脚本产出并校验，不能手改。

### 20. Sentinel 单机限流在多副本下变成“限额 × 副本数”
- **现象**：抢单热点限流规则在进程内，API 扩副本后总放行量按副本数放大，热门任务仍能打穿下游。
- **根因与修法**：把“全局热点预算”放在进程内。退役 Sentinel 适配器，改为 Redis Lua 令牌桶（按 `errandId`，跨副本共享）；Redis 不可用降级本机固定窗口（精度下降、入口不整体不可用）；正确性仍由名额预占 + DB CAS 兜底。
- **教训**：任何“全局限流”的计数器必须在共享存储里；降级路径要明确写出精度损失，而不是假装没发生。

### 21. Redis-only 候选队列在 Redis 丢数据后失去公平性
- **现象**：候选队列只在 Redis ZSET，Redis 重启/淘汰后候选丢失，递补机会静默消失，且无法审计“谁排过队”。
- **根因与修法**：把“机会”这种业务事实放在可丢组件里。新增 `candidate_offer`（DB 权威）：`uk_candidate_round_runner` 唯一、`priority` 排序、`FOR UPDATE SKIP LOCKED` 领取 + 租约；Redis ZSET 仅在 `candidate.store=redis` 时作为可选加速。
- **教训**：缓存可以丢，业务事实不能丢；判断标准是“丢了以后业务语义是否改变”。

### 22. 账户行随任务数线性增长，对账对象也跟着膨胀
- **现象**：每任务 2 行 `wallet_account`，任务越多账户表越大，对账按账户逐个核对，表体积与巡检成本线性上升。
- **根因与修法**：账务快照没有生命周期。新增 `wallet_account_archive` + `AccountArchiveJob`：终态任务超过保留期后，把零余额且无 HELD 托管单的账户搬迁归档（`SKIP LOCKED` + 单事务）；流水、托管单不归档，归档后 L1/L3 语义不变。
- **教训**：归档的前提是“归档不改变账务语义”；先定义可归档条件，再写搬运逻辑，最后用对账证明无差异。

### 23. 提现用“转移”还是“冻结”：账本口径与外部渠道的对齐问题
- **现象**：提现需要人工审核，若直接转移，审核期间钱已进平台户、拒绝时还要反向转；若冻结，冻结不写流水，容易与 `wallet_hold` 脱节。
- **根因与修法**：中间态没有建模。提现申请 `available → frozen` + `wallet_hold(HELD)`（不写流水）；通过时 `frozen` 转出到 `PLATFORM` 并记两腿流水；拒绝/超时解冻回可用；新增对账 L4 校验 `frozen == SUM(HELD hold)`。
- **教训**：支付类中间态要在数据模型里显式存在，并配一条对账口径；否则“冻结了多少”永远只能靠人工对账。

## 7. 进度快照

> 口径以 README 为准；分析报告正文的数字是写作时快照，不覆盖 README。

| 项 | 当前状态 | 证据 |
| --- | --- | --- |
| 代码基线 | 改造前基线 `5c1ecec`（2026-10-28）；P14 企业化增强已提交到 `feature/enterprise-hardening` 并部署验证（V10 修复旧卷 grab_request） | `git log --oneline`、`git status --short` |
| 工作区 | 分支 `feature/enterprise-hardening`：改动已提交，工作区干净；最新性能数据提交见 `f217d9b`、迁移修复 `V10` | `git status --short` |
| schema 版本 | Flyway `V1__baseline`（23 表）+ `V2–V10`（17 张新表 + V10 补建）= **40 张业务表**；`init.sql` 由 V1 生成 | `peergrab-core/src/main/resources/db/migration/`、`scripts/generate_init_sql.py --check` |
| 账户拓扑 | 每单 `ESCROW`/`COMMISSION`（`owner_id=errandId`）+ `PLATFORM(owner_id=0)` 运营户；`wallet_hold` 冻结、`wallet_account_archive` 归档 | `WalletRepository`、`AccountArchiveJob`、[ADR](../architecture/wallet-account-topology.md) |
| 后端测试 | **465 项/42 个 IT 报表/0 失败（2026-11-06）**；350 项/93 IT 是 P13 旧测试集口径 | [README](../../README.md)、`tools/summarize_tests.py` |
| 前端构建 | 改造中：新增 React Router / TanStack Query 等依赖，`npm run build` 需按最终状态复核 | `peergrab-frontend/package.json` |
| 生产版本 | 企业化增强已在 ECS 部署；Flyway V1→V10（含 grab_request 补建），旧镜像保留 rollback 标签 | [后端 README](../../peergrab-backend/README.md) |
| HTTP 压测工具 | 2026-11-04 最终评测：Vegeta 固定到达率 + Java 客户端，代码基线 `5c1ecec`（**改造前**） | [最终评测](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md) |
| 自动结算测量 | `AutoSettleTimelineProbe`，scan-only profile，无 HTTP 替代物 | 同上 |
| 可观测 | Prometheus/Grafana + 11 条告警；新增可选 Micrometer Tracing + Zipkin overlay（默认关）；仍无日志聚合/Alertmanager | observability overlay、[config-reference](../architecture/config-reference.md) |
| 容量结论 | 有 2026-11-06 VPC 跨机有限窗口；无全站容量/SLA | [根 README](../../README.md#实测与边界) |

### 测试数为什么有多个版本

- **141**：2026-09-25 隔离栈冒烟（[smoke 报告](../../peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)）。
- **214**：2026-09-27 首次上线版本。
- **223**：2026-09-28 优化版。
- **267 / 1 跳过 / 73 IT**：分析报告 §0 的实跑快照。
- **289 / 0 跳过**：第二轮审计后的快照（§9.4）。
- **318 / 80 IT**：2026-10-22 P11 口径（新增每单账户相关测试）；更早的 308/78 IT 为第三轮审计后口径。
- **332 / 85 IT**：2026-10-28 P12 口径（新增持久幂等抢单 v2：9 项单测 + 5 项 IT）；与上一行不同代码与测试集，不能拿来算“测试增长”。
- **350 / 93 IT**：2026-10-28 P13 口径（新增跑腿双桶限流与内部端点凭证：7 项单测 + 3 项 IT；交付前审查补强 +3 项单测、+5 项 HTTP 契约 IT）。

这些数字对应不同代码与测试集，不能拿来算“测试增长”或“覆盖率提升”。**P14 已重算**：企业化增强后全量为 465 项/42 个 IT 报表/0 失败（2026-11-06），350/93 不能代表当前工作区。

## 8. 已知边界与后续路线

### 8.1 诚实边界

1. **单 ECS、单 MySQL/Redis/Broker**：无主从、无多活、无自动故障转移；容器重启靠 Compose `restart`。
2. **钱包竞争仍在、系统户热点已消除**：2026-10 改为每单 `ESCROW`/`COMMISSION` 账户，全局系统户串行点消失；剩余竞争是同一跑腿/发单人 USER 钱包与批量页内共享账户；账户行随任务数增长已由 `AccountArchiveJob` 归档控制；L4 冻结对账新增一次聚合；旧 32–39/118–119 TPS 已退役。
3. **单名额 + 分片未进运行链路**：公开 API 限制 `slotTotal=1`；ShardingSphere 只在 lab，当前仍是单库，不能宣称已分片。
4. **无外部渠道对账**：只有内部 L1–L4（L4 为冻结口径）；充值/提现是 Mock 渠道 + `PLATFORM` 虚拟户，没有真实支付/银行流水、T+1 差错处置、资金熔断。
5. **纯抢单 + 风控薄**：无智能派单/ETA/顺路/背单量；有信用分、在途上限、角色分离、学生认证，但无设备/IP/关系图谱、刷单识别、名单与处罚。
6. **仲裁有证据链但流程仍轻**：V3 提供争议单/证据/裁决记录，支持 `RUNNER`/`PUBLISHER`/`SPLIT`；仍无申诉、时限、众包评审。
7. **可观测有可选 tracing，但不闭环**：Micrometer Tracing + Zipkin overlay 默认关闭，无生产 Collector、日志聚合与 Alertmanager；生产未部署持续看板。
8. **身份真值已进库，但仍不是生产身份体系**：`app_user`/RBAC/学生认证已落地；没有 KYC/短信/OSS，演示口令与 9001/9002 仅用于演示，生产必须关闭 demo。
9. **S6 故障口径**：2026-11-04 基线 Broker 暂停 30s 时结算约 180ms 返回、DB 已 SETTLED、恢复后 outbox 约 3s 投递；但仍是单节点单次冒烟，不是持续积压/排空或 HA 证明。
10. **无长期稳态容量**：读容量是 60 秒窗口；S1/S4 是短批次/尖峰；2026-11-06 有 VPC 有限复测，但仍不能外推全天候 QPS/TPS。
11. **v1 抢单端点仍在**：`/grab` 与 `/grab-v2` 并存，跑腿预算只覆盖 v2 入口；切换完成后应删除 v1。
12. **归档后查询面变大**：账户查询与 L2 需同时考虑 `wallet_account` 与 `wallet_account_archive`；大账户量下的对账耗时仍 `[待补充]`。

### 8.2 后续路线（按收益/风险排序）

1. **先修 S6 默认配置的提交后阻塞**：把延迟双删/首轮超时消息全部改为有界后台投递（部分已做），用 Broker 暂停 + 持续结算复测，直到客户端不再超时。
2. **结算热点专项（P11 已实现，2026-11-06 当前 HEAD 复测）**：每单 `ESCROW`/`COMMISSION` 账户 + 64 个独立跑腿钱包后，VPC 500/64 达到 **304.2 TPS、P99 328.6ms、0 错误**；200/32 同机 257.9 TPS、P99 193.7ms。剩余边界是长稳态、多机与账户行增长的对账成本，不能把短批次当稳态容量；旧 387.7 为改造前基线。
3. **长稳态与混合负载**：按 [多用户混合负载](../../peergrab-backend/bench/MIXED_WORKLOAD.md) 跑 30 分钟，补多游标页、多用户、读写混合；当前样例是“待执行方案”，不是已实测。
4. **S6 连续故障窗口**：Broker 故障下持续结算 + outbox 积压/排空曲线；Redis 网络延迟与主从切换；MySQL 连接受限；Worker 强杀。
5. **测试基础设施**：IT 仍依赖固定端口/常驻中间件，无 Testcontainers；本地 `mvn test` 会跳过 IT，必须靠 CI 的 `-Dpeergrab.it=true` 与报告断言。
6. **可观测闭环**：tracing、日志聚合、Alertmanager；把“超卖计数/资金差异/到期未处理”做成可告警指标。
7. **身份与风控**：RBAC/学生认证已落地（Enterprise-aligned）；剩余真实 KYC/短信/OSS、登录限速多实例化、设备/IP 风控；生产禁用 demo。
8. **企业化增强上线**：已完成 ECS 部署与 Flyway V10 修复验证；后续合并主分支前仍需评审、回滚演练，并把 V10 纳入发布清单。
9. **P14 性能复测**：改造后链路（身份/计价/支付/追踪/DB 候选）必须在 ECS 隔离栈重跑 S1/S2/S4/S5/S6，并把 2026-11-04 明确标为“改造前基线”。

### 8.3 不应该再出现的表述

- 把四层防护说成“五层”（候选队列、失败回补、扫描兜底都不是同步裁决层）。
- 把 `2,000 ÷ 8.869` 说成“抢单 TPS”。
- 把 600 RPS 长档说成“三轮零错误”（实际第二轮 1 次连接超时，第三轮未跑）。
- 把 S4 短批次 34.72 TPS 说成“稳定结算容量”。
- 把 S5 的 HTTP P99 或 MQ 消费进度当成 Worker 到期延迟。
- 把不同工具、不同链路、不同窗口的数字直接算“优化提升百分比”。
- 把“Sentinel 单机热点限流”说成抢单主防线（已退役，当前是跨副本 Redis 令牌桶）。
- 把旧 MQ-vs-扫描数字（9.512s / 25.100s）当成当前自动结算口径（已退役，当前是 scan-only P99 11.3s）。
- 说“企业化增强后性能与改造前持平”（只有 2026-11-06 有限场景证据，不能外推全站/长期）。
- 说“已接入真实支付/银行存管/KYC/OSS”（全部是 Mock/本地适配器，属 Demo stub 边界）。

## 9. 核对入口

```bash
# 代码基线
git log --oneline --stat

# 当前测试（需要隔离 MySQL/Redis；会改测试库数据）
cd peergrab-backend
mvn -B -ntp -Dpeergrab.it=true test

# 只跑某一个 IT
mvn -B -ntp -Dpeergrab.it=true -Dtest=GrabConcurrencyIT test

# Flyway/生成物一致性（仓库根）
python3 scripts/generate_init_sql.py --check
```

延伸阅读：

- [架构设计与技术选型](../architecture/架构设计与技术选型.md)
- [配置参考](../architecture/config-reference.md)
- [不变式与对照实验](../architecture/invariants-and-control-experiments.md)
- [压测方法论](../benchmark/methodology.md)
- [评测资产目录](../../peergrab-backend/bench/ASSET_CATALOG.md)
