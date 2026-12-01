# API / Worker 边界补齐验证 · 2026-11-26

本轮基于 HEAD 5bf5ef5 及当前未提交工作区实施。结果来自本机隔离 MySQL 8.0.40、Redis 7.4、Temurin 21 容器和真实应用代码；未操作生产环境。

## 已实施

- Worker 增加 critical、delivery、maintenance 三类角色开关；全局维护及到期扫描由数据库时钟租约互斥，已有按记录领取、业务 CAS 和幂等仍保留。
- 默认维护并发为 1；收紧自动结算批次、事务/查询预算，部署文件设置 CPU、容器内存和停机预算。
- 首轮抢单超时记录与抢单事务一起提交或回滚；消息投递仍在事务外。
- 共同业务配置集中到 core 资源，运行时以有效配置摘要检查漂移；部署新增一次性迁移服务，API 与 Worker 各自等待迁移成功。
- 监控覆盖各调度通道、采样新鲜度及支付/到期积压；18 条规则、14 个面板。

设计、参数和升级要求见 [运行边界说明](../architecture/api-worker-boundaries.md)。

## 回归与故障验证

| 模块 | 测试数 | 失败 / 错误 / 跳过 |
| --- | ---: | --- |
| peergrab-shared | 10 | 0 / 0 / 0 |
| peergrab-core | 274 | 0 / 0 / 0 |
| peergrab-bench | 19 | 0 / 0 / 0 |
| peergrab-bootstrap | 196 | 0 / 0 / 0 |
| peergrab-worker | 39 | 0 / 0 / 0 |

合计 **538 项，0 失败、0 错误、0 跳过**；bootstrap 包含 50 份 IT 报告，真实连接隔离 MySQL/Redis。此数量限于本轮执行的 shared/core/bench/bootstrap/worker 模块，不把未执行的实验模块或前端测试计入。

命令：在 peergrab-backend 执行 `mvn -B -ntp -pl peergrab-bootstrap,peergrab-worker -am -Dpeergrab.it=true -Dspring.test.context.cache.maxSize=4 test`，通过 PEERGRAB_TEST_DB_PORT / PASSWORD / REDIS_PORT 指向隔离中间件。该上下文上限已写入 Surefire 默认配置，后续可省略命令行覆盖，防止不同测试配置的连接池叠加耗尽测试库连接。

实际容器检查：

1. 空 schema 独立迁移至 V15，迁移进程未启动 API/Worker 的契约成员。
2. 两个 Worker 同时运行；关闭维护角色的实例保留关键任务通道。
3. 新 Worker 使用不一致费率时启动被拒绝。
4. SIGKILL Worker 后 API 仍就绪；恢复 Worker 后待发事件继续推进，重放未重复生成通知。
5. TCP 接收连接但不回应的 MQ 黑洞下，自动结算仍由数据库扫描完成，流水平衡；API 就绪、fast 通道继续心跳、资金通知保留 PENDING。
6. 阻塞 payment 调度线程的测试验证其他通道继续心跳，同时整体调度健康检查转为 DOWN。

生产、分布式、基础+完整+基准三组 Compose 均通过 config --quiet。Prometheus v3.13.2 的 promtool 检查通过全部 18 条规则，支付通道停滞与支付积压两个规则测试通过。

## 相同应用资源预算的进程对照

同样的 API/Worker Spring 上下文分别放在一个或两个 JVM 中。仅改变进程组合，并不代表经过专门优化的单 Spring 上下文方案。总应用 CPU 配额 3，总容器内存上限 1920 MiB，总 Java 堆上限 1280 MiB；数据库与 Redis 是两组共享的外部测试资源，不计入应用预算。

负载为真实对账 SQL + 合成内存分配（每 30 ms 分配 4 MiB、最多保留 32 MiB）。每轮预热 10 秒，随后对列表接口按 100 RPS 发起 30 秒请求；顺序单/双/双/单。测试机并非独占环境。

| 轮次 | 拓扑 | 请求数 | 错误 | P50 ms | P95 ms | P99 ms |
| --- | --- | ---: | ---: | ---: | ---: | ---: |
| 1 | 单 JVM | 3000 | 0 | 1.677 | 2.360 | 3.266 |
| 2 | 双 JVM | 3000 | 0 | 1.688 | 2.384 | 3.033 |
| 3 | 双 JVM | 3000 | 0 | 1.683 | 2.403 | 3.126 |
| 4 | 单 JVM | 3000 | 0 | 1.682 | 2.445 | 3.583 |

共 **12,000 次请求，0 错误**。两种拓扑在该低负载样本下表现接近；只有每种拓扑两轮观测，没有置信区间，不能把约零点几毫秒的差异宣传为稳定性能提升，更不能由此证明必须双进程。双进程的保留依据主要是已验证的故障与运行角色隔离。

## 证据与复现

- [机器可读结果与 Jar 摘要](../../peergrab-backend/bench/reports/runtime-boundaries-20261126.json)。
- [测试启动器和运行脚本](../../peergrab-backend/bench/topology/README.md)。
- 原始日志与结果保留于本机 `/tmp/peergrab-worker-hardening-20261126/`；最终四轮在 comparison-valid，MQ 黑洞在 mq-blackhole，整套回归在 tests-2.log。
- 早期测试环境的 UTC/MySQL 连接预算不匹配，以及压测脚本命名冲突产生的失败记录保留用于追溯，均未计入有效结果。

生产状态：本轮仅修改工作区并执行隔离验证，未部署生产、未提交 Git。升级须先执行新增 migrate 服务并协调业务配置，真实支付渠道与生产数据规模的容量验收仍需另行执行。
