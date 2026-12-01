# API / Worker 运行边界与验证（2026-11-26）

## 定位与职责

保留一个共享业务核心、一个数据库和两个运行角色。API 接收交互请求并完成必要的本地事务；Worker 推进超过单次请求生命周期的工作。拆分提供 JVM、调度及连接池隔离，不能消除共享数据库锁、I/O 和同宿主机资源竞争。

Worker 的三个角色默认全部启用，可以按实际积压与资源需求独立关闭：

| 配置 / 环境变量 | 工作 | 多实例策略 |
| --- | --- | --- |
| peergrab.worker.roles.critical / PEERGRAB_WORKER_ROLES_CRITICAL | 到期处理、自动结算、抢单与支付恢复、截止时间修复 | MQ 消费与业务 CAS/幂等；支付/请求按记录领取；到期扫描由数据库租约互斥 |
| peergrab.worker.roles.delivery / PEERGRAB_WORKER_ROLES_DELIVERY | Outbox 投递、资金通知、缓存失效消费 | 领取令牌与租约、消费者业务唯一键 |
| peergrab.worker.roles.maintenance / PEERGRAB_WORKER_ROLES_MAINTENANCE | 对账、榜单、信用校准、清理与缓存巡检 | 全局任务用 ShedLock JDBC/数据库时钟；布隆保留 Redisson watchdog 锁 |

一个维护任务在多个 Worker 上被调度时，未领取到锁的调用直接跳过；其他角色继续工作。数据库任务锁会续约，进程崩溃后租约到期可重新领取。租约互斥不等于恰好一次：暂停超过租约、重试、外部系统故障仍须由业务状态和幂等处理，不能用调度锁替代资金事务。

默认仍部署一个 Worker。需要扩容消费能力时，可增加 Worker 副本；如维护负载明显不同，可用同一镜像启动仅 maintenance 角色的实例，把其他实例的 maintenance 关闭。不同实例的雪花 ID 仍通过现有数据库节点租约分配。

全局扫描锁减少重复扫描，并不实现任务分片。纯 scan-only 模式下，新增副本主要提供接管能力，扫描吞吐仍受单扫描者的批次与时间预算约束；需要更高吞吐时应按校区/任务分片，并用到期积压年龄验证容量。

## 持久交接

抢单事务现在同时写任务 CAS、抢单记录、状态日志和首轮超时 local_message；登记失败整笔回滚。提交后即时 MQ 发送只是优化，丢失内存发送任务不会丢失持久任务。旧数据恢复路径仍可幂等补登记；数据库截止时间扫描继续覆盖消息缺失和失效。

资金操作仍在本地事务里写资金事实和 fund_event_outbox。Worker 不重新给用户入账，消费端生成持久通知。重发允许重复，业务唯一键去重。API 的 WebSocket 会话维护、本地上传文件巡检留在资源所属进程。

## 配置与发布

共享默认值集中在 peergrab-core/src/main/resources/peergrab-business.properties，API 与 Worker 均通过 spring.config.import 引用。连接池、端口、线程池、任务角色等运行参数仍放在各自配置中。配置测试禁止在两份应用配置中重复声明共享键。

RuntimeContractGuard 对解析环境变量、CLI 后的业务/协议配置生成摘要。启动注册在 MySQL 互斥行下完成，不兼容的活跃实例不能同时注册。成员每 10 秒续约，租约 90 秒；续约失败会使健康检查失败，持续 60 秒或发现不兼容配置时关闭进程。摘要不包含密码和令牌。

该保护检查的是有效配置与显式协议版本，不是对所有代码变更的自动兼容性证明。改变费率、确认期限、候选存储或消息协议等共同语义时，应停止旧角色并协调切换；重大不兼容协议变更需更新 peergrab.runtime-contract.version。不能仅换一个进程的环境变量后要求另一进程继续按旧规则运行。

部署编排新增一次性 migrate 服务，复用 API 镜像，以 --peergrab.migration.only=true 启动最小 DataSource/Flyway 上下文。它不装配业务服务、HTTP、Redis、MQ 或任务调度。MySQL 命名锁串行化不同部署主机的迁移，包含首次创建 Flyway history 表的阶段。

API 与 Worker 均等待 migrate 成功后启动；生产/完整/分布式 Compose 关闭二者自身的 Flyway。Worker 不再等待 API readiness。直接运行本地开发 API 时仍允许自动迁移；直接运行 Worker 前须先迁移。

V15 增加 worker_job_lock、runtime_contract_mutex、runtime_contract_member。升级应先构建匹配版本的镜像，再执行 migrate；基准测试镜像覆盖文件也必须使用支持迁移入口的最新 API 镜像。迁移为新增表；应用回退前仍需核对消息/业务契约，勿自动删除协调表。

## 资源预算

| 项目 | 默认预算 |
| --- | --- |
| API 容器 / Java 堆 / CPU | 1152 MiB / 768 MiB / 2 CPU |
| Worker 容器 / Java 堆 / CPU | 768 MiB / 512 MiB / 1 CPU |
| 迁移进程 | 384 MiB / 192 MiB / 0.5 CPU |
| Worker 数据库池 | 最大 10，连接获取超时 3 秒 |
| Worker 单条 JDBC 查询 | 10 秒 |
| 维护调度池 | 1 个线程；其余到期、支付、MQ 发送/重连分别使用独立池 |
| 自动结算 | 默认每页 25 条、最多 5 页、扫描预算 10 秒、事务预算 10 秒 |
| 可观测性 | 独立调度池，每 15 秒采样，避免维护队列堵住监控自身 |

这些是可调整的起始预算，不是性能承诺。单条语句超时、事务超时、扫描循环预算和 HTTP 截止时间含义不同；循环检查不会强行中断正在执行的外部调用。容量变化时同时观察数据库池等待、锁等待和业务积压，再调整批次与并发；不要仅增加连接数。

## 健康与业务延迟

workerScheduler 检查每个已启用调度通道。支付或 MQ 发送池停滞时，不会被 fast 调度池心跳掩盖。关闭维护角色的实例不检查维护池。

新增指标：

- peergrab.worker.scheduler.heartbeat.age.seconds、peergrab.worker.scheduler.active：调度通道年龄与活动线程。
- peergrab.worker.task.invocation、peergrab.worker.task.running.seconds、peergrab.worker.task.failures：调度调用时间、持续运行时间及未处理异常；调用结束不代表业务已成功。
- peergrab.worker.metrics.last.success.timestamp：数据库积压采样的新鲜度。
- 原有支付待处理年龄、确认/结算逾期年龄均接入告警。

初始告警预算：常规通道心跳 30 秒、维护 300 秒、采样新鲜度 60 秒、支付待处理 120 秒、确认逾期 30 秒、结算逾期 60 秒，再叠加各规则的持续观察窗口。应按产品目标与渠道表现校准。Prometheus 的 up 只表示抓取可达，不等价于 readiness，也不等价于业务推进。

## 验证与证据

本轮执行结果见 [2026-11-26 验证报告](../benchmark/api-worker-validation-20261126.md)。

新增测试覆盖并发配置注册、过期旧配置不能重新加入、独立锁提供者竞争与失效恢复、角色关闭、支付池阻塞时其他池仍健康，以及首轮超时登记与抢单的提交/回滚原子性。

可重复的进程/资源对照见 ../../peergrab-backend/bench/topology。对照保留相同 API/Worker Spring 上下文，比较一 JVM 与两 JVM；合成内存分配压力与真实对账查询并行。不能把该小规模实验称为生产吞吐上限，也不能保证双进程在所有负载下都更快。

正式环境尚需按真实账户分布、数据规模、真实支付渠道与目标故障恢复时间进行容量验收。本次变更和本机验证不表示已部署生产。

参考：[ShedLock 官方说明](https://github.com/lukas-krecan/ShedLock)、[Web–Queue–Worker 架构](https://learn.microsoft.com/en-us/azure/architecture/guide/architecture-styles/web-queue-worker)。
