# 决策分级表（Decision Register）

> 目的：同一个项目里允许“生产级实现”和“演示占位”共存，但不允许**用同一套话术描述不同级别**。
> 所有 README、简历、面试回答、压测报告在引用某个组件前，必须先说明它属于哪一级。

## 1. 四级定义

| 级别 | 含义 | 对外可以怎么说 | 对外不能怎么说 |
| --- | --- | --- | --- |
| **Core** | 项目主题链路：正确性/一致性/并发/资金/异步，按生产标准实现并有测试/对照实验 | “按生产口径实现”“有并发/故障测试证明” | — |
| **Enterprise-aligned** | 真实企业需要的业务能力，本期按可运行的最小完整链路实现；外部依赖用端口/模拟适配器 | “按企业常见模型实现，外部通道是 mock/适配器” | “已接入真实支付/OSS/KYC” |
| **Demo stub** | 为演示链路保留的占位实现，边界已声明 | “演示占位，不在本期范围” | “完整/生产级/高可用” |
| **Lab** | 离线对照实验，不进入运行包 | “选型对照/实验模块” | “已落地/已接线” |

## 2. 当前分级

### Core（生产口径）

| 组件 | 实现位置 | 证据/边界 |
| --- | --- | --- |
| 发布即托管：任务/托管单/账户/复式分录同一本地事务 | `PublishErrandUseCase`、`WalletPosting` | 同一 MySQL 事务；无跨服务写 |
| 抢单防超卖：Redis Lua 预占 + DB CAS + 唯一索引终裁 | `grab.lua`、`JdbcErrandRepository` | 不超卖对照实验 + 唯一约束 |
| 持久幂等抢单 v2 + Worker 恢复 | `grab_request`、`GrabRequestRecoveryJob` | requestId/payload hash/租约；崩溃收敛 |
| 一单一户 + 复式记账 + 三层对账 | `wallet_account`、`wallet_ledger`、`ReconciliationJob` | L1/L2/L3；资金不变式 |
| Outbox/本地消息表 + 延迟消息 + DB 扫描兜底 | `local_message`、`fund_event_outbox`、RocketMQ、Worker | MQ 可关；扫描是兜底不是替代 |
| 缓存只加速：Cache Aside + 逻辑过期 + 互斥 + 空值 + 布隆 + TTL 抖动 | `RedisErrandCacheAdapter` 等 | 缓存不参与抢单/资金裁决 |
| 入口限流：Redis 跑腿三桶 + 单任务热点令牌桶（跨副本） | `runner-rate-limit.lua`、`errand-rate-limit.lua` | Redis 故障返回 503/本地降级 |
| 状态机与乐观锁 | `Errand`、`ErrandStatus` | 非法迁移拒绝 + CAS |
| 模块边界 | 10 个 Maven 模块 + ArchUnit | 依赖方向门禁 |

### Enterprise-aligned（本期新增）

| 组件 | 实现方式 | 外部边界 |
| --- | --- | --- |
| 身份/RBAC/学生认证 | `app_user`/`user_role`/`student_verification` + BCrypt + 角色策略 | 自助注册 + 管理员审核；真实实名/KYC 未接 |
| 仲裁证据与部分分账 | `dispute_case`/`dispute_evidence`/`arbitration_record` + 比例分账 | 证据文件本地存储；未接对象存储 |
| 双向评价与信用联动 | `review` + `credit_event`（30 天窗口、幂等） | 规则可配置；未接反作弊 |
| 校区楼栋距离计价 | `campus_building`/`pricing_rule` + Haversine + 报价接口 | 单校区 seed；未接地图 SDK/ETA |
| 模拟支付/充值/提现 | `PaymentGatewayPort` + `MockPaymentGatewayAdapter`、平台户、冻结 | 真实支付/银行存管未接 |
| 后台运营 | 管理员角色 + 审核/查询/对账/outbox 端点 + 审计 | 无独立运营前端产品化 |
| Flyway 增量迁移 | V1 基线 + V2+ 迁移；`init.sql` 由 V1 生成 | 演示/测试默认走 Flyway |
| 链路追踪 | Micrometer Tracing + Brave/Zipkin + MQ 头传播 | 本地 Zipkin；未接生产 Collector/告警 |

### Demo stub（明确占位）

| 组件 | 现状 | 边界 |
| --- | --- | --- |
| 真实支付/银行存管/二清 | 虚拟资金 + 平台户 | 无牌照、无渠道回单与外部对账 |
| 真实 OSS/KYC/短信 | 本地文件存储 + 演示身份 | 端口已留，适配器未实现 |
| 高可用/多可用区/容灾 | 单机 MySQL/Redis/MQ + 单 ECS | 无 HA、无长期稳定性验证 |
| 微服务/Seata/K8s | 模块化单体 + Compose | 不声称已拆微服务 |
| 分片运行链路 | `peergrab-sharding-lab` 离线模块 | 未接线；`campus_id` 只是预留键 |
| 运营后台产品化/风控体系/IM | 最小管理端点 | 不在本期范围 |

### Lab / Retired

| 项目 | 状态 |
| --- | --- |
| `peergrab-sharding-lab` | Lab：ShardingSphere 规则与分片算法对照，不进运行包 |
| `peergrab-txmsg-lab` | Lab：RocketMQ 事务消息协议仿真，与 Outbox 对照，不进运行包 |
| 延迟双删 | 可选对照；默认关闭，生产更常用 lease/CDC 等方案 |
| Sentinel 单机热点限流 | Retired：已由跨实例 Redis 令牌桶替代 |
| 2026-11-04 之前的压测数字 | Retired：已从报告清理，不得再引用 |

## 3. 使用规则

1. **对外表述先报级别**：例如“Redis 令牌桶（Core，跨副本）”“模拟支付（Enterprise-aligned，Mock 渠道）”“真实支付（Demo stub，未接）”。
2. **性能数字只属于 Core**：压测数字必须带工具/窗口/配置/是否 TLS；不得把 Demo stub 的能力写成容量承诺。
3. **外部依赖必须有端口**：支付、文件、实名等以端口 + mock/本地适配器落地，真实通道是替换适配器而不是改业务用例。
4. **新增组件先登记**：新增/降级/退役组件时同步更新本表，否则 README/报告不得引用。
5. **面试口径**：可以讲“为什么这样设计 + 代价 + 替换路径”，但不要用 Enterprise-aligned/Demo stub 冒充 Core。

## 4. 维护

- 本表由架构负责人维护；与 `README.md`、`docs/README.md`、`docs/architecture/design-benchmark.md` 同步。
- 评审 checklist：新增能力是否回答了“级别、证据、边界、替换路径”四个问题？