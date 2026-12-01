# PeerGrab 后端

PeerGrab 的 Java 后端负责任务状态、抢单裁决、资金过账及异步流转。API 与 Worker 分进程，复用同一套业务 Service、模型和数据访问组件；[项目展示、架构图与功能截图](../README.md)位于仓库首页。

2026-11-26 的角色分工、V15 协调表、独立迁移、资源预算及验证见 [API/Worker 运行边界](../docs/architecture/api-worker-boundaries.md)。

## 业务与模块

```text
peergrab-backend/
├── peergrab-shared/          金额、错误码、ID、消息与实时协议
├── peergrab-core/            Model / Service / Repository / Integration / Support
├── peergrab-bootstrap/       API 启动、Controller、鉴权与 WebSocket
├── peergrab-worker/          消费者、扫描、补偿、自动结算和对账
├── peergrab-bench/           离线压测客户端
├── peergrab-sharding-lab/    离线分片规则实验
└── peergrab-txmsg-lab/       离线事务消息协议实验
```

发布时资金进入托管；一个任务目前只有一个名额。并发抢单以 Redis Lua 降低冲突、MySQL CAS 和唯一索引作最终裁决。确认、取货、送达后结算；取消走退款，争议由仲裁员处理。`availableActions` 从服务端按身份和状态计算，前端依此显示按钮。雪花 ID 在 JSON 中序列化为字符串，防止 JavaScript 精度损失。

Worker 消费 RocketMQ 延迟及资金事件，并通过数据库扫描、本地消息表和资金事件 outbox 补偿；MQ 不可用时资金本地事务仍可提交。结算、退款和仲裁依赖同库事务、业务号唯一约束与资金对账。当前运行环境是**单 MySQL 数据源、单 ECS 部署**；ShardingSphere 规则和算法测试已隔离在 `peergrab-sharding-lab`，不进入线上分片链路。完整取舍见[架构设计](../docs/architecture/架构设计与技术选型.md)及[生产部署及迁移](docker/ECS_DEPLOY.md)。

## 发布事务与幂等重试

发布先做参数/身份校验、查询成功请求和服务端报价，再用独立的 `TransactionTemplate` 完成幂等认领、每单账户、钱包过账、流水、托管单、任务状态及状态日志。事务内重新检查请求唯一键，两个并发请求即使准备了不同报价，也只采用首次成功提交的金额。发布入口不接受外层事务，以保证后处理开始前连接已经归还；死锁重试复用整笔幂等操作，最多 3 次，每次失败先回滚。

Flyway V12 在 `publish_request.quote_snapshot` 保存完整服务端报价，与资金和任务同事务提交。成功请求重试读取原报价、原金额及任务当前状态，不受后来改价、楼栋改名或规则停用影响。V12 前的记录没有完整报价时只省略费用分解，原任务金额仍可重放，不按新规则补算。

Redis 名额、布隆登记、缓存失效在事务提交且连接归还后执行。布隆登记继续在返回成功前完成，避免直接改为后台异步造成新任务短暂查不到；缓存失败仍由现有降级、巡检和重建机制处理。前端成功提示使用响应中的实际托管金额。

`PUBLISH_TRANSACTION_TIMEOUT_SECONDS` 默认 5 秒，通过 Spring 事务预算传递给 JDBC 语句超时，用于约束 SQL 和锁等待；它不是整个 HTTP 请求的硬截止时间，也不同于 Hikari 的 3 秒连接获取超时。观察 `peergrab.publish.phase{stage=request|validation|replay_read|quote|db_transaction|post_commit}`、`peergrab.publish.transaction.timeouts`，并结合已有的 `peergrab.wallet.account.lock` 和 Hikari active/pending 指标调整预算。阶段标签为固定集合，不包含用户或任务 ID。

## 支付恢复与交易边界

钱包充值与提现要求传入 `requestId`。同一用户在同一种操作下按原金额重试时重放原订单，金额变更返回 `REQUEST_CONFLICT`。V13 为旧请求回填作用域键，保留原业务号。审核通过将提现置为 `PAYING`，Worker 再调用模拟出款渠道。结果不明时保留冻结和原渠道订单号并继续恢复。明确成功时才过账，明确失败时解冻。更新 API 后应同时更新 Worker，使待处理订单可以恢复。

确认截止时间由 MySQL 在锁定任务行后校验。确认、取货、送达和发起争议在归还数据库连接后刷新缓存和推送。递补时从数据库重新读取用户角色、账号状态和学生认证。裁决记录与任务、资金和争议关闭同事务提交。历史裁决缺记录时，恢复使用原状态日志和实际流水，历史理由缺失时保留为空。

状态更新、单笔资金过账和批量结算的事务预算分别为 5、10、10 秒。配置键为 `peergrab.errand.status-transaction-timeout-seconds`、`peergrab.trade.fund-transaction-timeout-seconds` 和 `peergrab.settle.batch-transaction-timeout-seconds`。用 `peergrab.trade.transaction` 观察各类数据库事务用时，并在 Worker 观察确认、自动结算、充值和出款的最老未完成订单。抢单容量由 `peergrab.grab.max-in-flight` 和 `peergrab.grab-request.max-in-flight` 控制，遇到满载时客户端可退避继续。

API 侧每分钟巡检一批本地上传文件。仅清理超过 24 小时且无元数据和业务引用的文件。V14 为附件引用检查建立索引。`peergrab.files.min-free-bytes` 默认预留 64 MiB 可用空间，可按上传卷容量配置。

## 身份与角色

身份真值在 MySQL：`app_user` + `user_credential`（BCrypt）+ `user_role`（USER/ARBITRATOR/ADMIN），token 只是凭证。9001=ARBITRATOR、9002=ADMIN；`ActorRolePolicy` 禁止管理员/仲裁员发布与抢单，仲裁用例再校验当事人回避。仲裁方向由 `ArbitrationFavor.fromWire` 严格解析 `RUNNER`/`PUBLISHER`/`SPLIT`，非法值返回 `INVALID_ARGUMENT`；ADMIN 可作为平台兜底裁决（仍不得裁决自己的争议）。登录响应同时带 `roles[]` 和兼容 `role`；登录失败由 `LoginAttemptGuard` 按 IP+userId 限速（默认 5 次/60 秒窗口、锁 300 秒，优先 Redis 原子计数，故障降级本机）。演示身份 1001/2001/2002/9001/9002 与口令仅供本机/公开演示，生产须关闭 demo 并接真实身份。

## 可观测性

API 与 Worker 都暴露 `/actuator/prometheus`，含 JVM、HTTP、Hikari、业务结果计数，以及资金 outbox、延迟消息、对账差异和缓存失效失败指标。仓库另提供叠加文件 [`docker/docker-compose.observability.yaml`](docker/docker-compose.observability.yaml)：与基础栈一起启动并加 `--profile observability`，即得到 Prometheus（`127.0.0.1:29090`）与 Grafana（`127.0.0.1:23000`），18 条告警规则覆盖进程存活、outbox 积压与老化、延迟消息 dead、对账差异、双删失败、API 非 OK 比例与 `INTERNAL_ERROR`。使用方法与指标口径见 [observability/README.md](docker/observability/README.md)；已接 Micrometer Tracing + Brave/Zipkin（HTTP/MQ/Worker span；默认关闭，observability overlay 打开），边界是暂无日志聚合与 Alertmanager。

## 启动全栈演示

需要 Docker 和 Compose v2。在仓库根目录执行：

```bash
cd peergrab-backend/docker
cp -n .env.example .env
docker compose -f docker-compose.yaml -f docker-compose.full.yaml --env-file .env config --quiet
docker compose -f docker-compose.yaml -f docker-compose.full.yaml --env-file .env up -d --build
docker compose -f docker-compose.yaml -f docker-compose.full.yaml --env-file .env ps
```

默认 Web 入口为 `http://127.0.0.1:25173`，API 调试端口为 `28080`；浏览器通过 Nginx 同源访问 `/api` 和 `/ws`。演示账号为 `1001 / demo1001`（发单人）、`2001 / demo2001`、`2002 / demo2002`（跑腿者）、`9001 / demo9001`（仲裁员）。这些公开凭据仅供本机 Compose 演示；正常应用配置默认禁用演示登录。

本机完整演示栈默认使用 Redis Session；[生产栈](docker/ECS_DEPLOY.md)使用 MySQL 真值的 JWT，以便 Redis 故障时仍能校验已签发令牌，并要求至少 32 个 UTF-8 字节的 `PEERGRAB_AUTH_JWT_SECRET`。已有 `peergrab-local` 数据卷升级前须按下节执行迁移；仅重建镜像不会重新运行 `init.sql`。停止演示栈使用相同两个 `-f` 参数执行 `docker compose down`，保留数据时不要加 `-v`。

### 已有本机 PeerGrab 数据卷升级

在 `peergrab-backend/docker` 中，先停写并备份独立的 `peergrab-local` 数据，再执行当前数据库迁移；全新数据卷由 `init.sql` 初始化，无须运行这些脚本。下面的备份目录须位于仓库外并限制访问。若旧库尚未具备 P6 的 `campus_id` 字段，先按[生产迁移说明](docker/ECS_DEPLOY.md)核对并执行 `migrate-p6.sql`。

```bash
docker compose --env-file .env -f docker-compose.yaml -f docker-compose.full.yaml stop app worker
PEERGRAB_COMPOSE_ENV_FILE="$PWD/.env" PEERGRAB_COMPOSE_FILE="$PWD/docker-compose.yaml" \
  ./backup-mysql.sh /path/to/private-backups
docker compose --env-file .env -f docker-compose.yaml exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-runtime.sql
docker compose --env-file .env -f docker-compose.yaml exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-query-indexes.sql
docker compose --env-file .env -f docker-compose.yaml exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-wallet-per-errand.sql
docker compose --env-file .env -f docker-compose.yaml exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-grab-request-v2.sql
docker compose --env-file .env -f docker-compose.yaml -f docker-compose.full.yaml up -d --build
```

2026-10 起抢单 v2 需要 `grab_request` 表；旧卷必须先执行 `migrate-grab-request-v2.sql`，否则 `/grab-v2` 与 Worker 恢复会因缺表报错。

2026-10 起资金账户改为“每任务一对独立 ESCROW/COMMISSION 账户”（`owner_id=errand_id`），`init.sql` 不再预置全局 `-1/-2` 系统户。已有卷必须先执行 `migrate-wallet-per-errand.sql`：它只迁移仍为 `HELD` 的托管单，把旧共享托管户余额转入每单托管户，并补齐每单佣金户；旧 `-1/-2` 行保留作历史流水归属。脚本可重复执行，执行前须停写、备份，在恢复副本上演练。

如果旧环境调整过确认或自动结算期限，执行 `migrate-runtime.sql` 前先按[生产迁移说明](docker/ECS_DEPLOY.md)在同一 MySQL 会话中设置原期限并验证回填。升级后检查 app、worker 的健康状态与 `/actuator/health/readiness`。

2026-09-27 首次在单 ECS 演示站部署 `2370c45`：旧卷先备份、在隔离 MySQL 中恢复并试跑迁移，再停写执行正式迁移。新资金事件使用 `errand-fund-event-v2` 普通 Topic；一笔上线验收交易的 outbox 为 `SENT`、持久通知已落库、消费组积压为 0。S5 压测夹具的截止时间修正见后续提交 `7da0a92`。2026-09-28 生产 API 与 Worker 已切换到 `5ace500`；[2026-11-04 最终评测](bench/reports/peergrab-current/report-20261104-final.md)覆盖当时版本的读容量、S4 结算、自动结算、S6 故障、S1 抢单与旧 IT 复验。

## 本机开发

需要 JDK 21、Maven 3.9+ 和 Node 20+。基础 Compose 栈提供 MySQL、Redis、RocketMQ；本机默认连接端口分别是 `3307`、`6380`、`8081`。以下命令以基础 Compose 默认端口为例：

```bash
cd peergrab-backend/docker
docker compose --env-file /dev/null up -d mysql redis rmqnamesrv rmqbroker
COMPOSE_ENV_FILE=/dev/null ./init-mq.sh
cd ..
mvn -DskipTests package
export PEERGRAB_AUTH_DEMO_ENABLED=true
export PEERGRAB_AUTH_DEMO_PASSWORD_1001=demo1001
export PEERGRAB_AUTH_DEMO_PASSWORD_2001=demo2001
export PEERGRAB_AUTH_DEMO_PASSWORD_2002=demo2002
export PEERGRAB_AUTH_DEMO_PASSWORD_9001=demo9001
java -jar peergrab-bootstrap/target/peergrab-bootstrap-1.0.0-SNAPSHOT.jar
```

另开终端在 `peergrab-backend` 启动 `java -jar peergrab-worker/target/peergrab-worker-1.0.0-SNAPSHOT.jar`。前端从 `peergrab-frontend` 运行 `npm ci && npm run dev`。四个演示口令须各不相同，正式身份系统不在这个演示实现中。

## 文档与配置口径

工程文档唯一入口见 [`docs/README.md`](../docs/README.md)：[设计基准](../docs/architecture/design-benchmark.md)、[消息一致性](../docs/architecture/messaging-consistency.md)、[分片设计](../docs/architecture/sharding-design.md)、[演进与踩坑](../docs/engineering/design-evolution.md)、[压测方法论](../docs/benchmark/methodology.md)。

共享业务配置集中在 `peergrab-core/src/main/resources/peergrab-business.properties`，两份应用配置禁止重复声明；有效环境覆盖由运行时契约守卫核对，源码配置由 `peergrab-bootstrap/src/test/java/com/peergrab/config/SharedConfigConsistencyTest.java` 门禁；测试数量以同一条 `mvn -Dpeergrab.it=true test` 命令配合 [`tools/summarize_tests.py`](tools/summarize_tests.py) 输出为准，不在多个文档里各写一套。

## API 与验证

REST 接口保持 `/api/auth`、`/api/errands`、`/api/wallet`、`/api/credit`、`/api/notifications`；`/ws` 提供实时推送。发布任务必须带 `X-Request-Id`：同一发单人用同一键和相同内容重试返回原任务，不重复托管；缺少该头返回 `INVALID_ARGUMENT`，服务端不会随机补键。

```bash
cd peergrab-backend
mvn test
```

默认只运行单测。集成测试会删除流水与托管单并重置账户，**只能连接可丢弃的独立测试 MySQL/Redis**，不能指向已有业务数据：

```bash
export PEERGRAB_TEST_DB_HOST=127.0.0.1 PEERGRAB_TEST_DB_PORT='<独立测试 MySQL 端口>'
export PEERGRAB_TEST_REDIS_HOST=127.0.0.1 PEERGRAB_TEST_REDIS_PORT='<独立测试 Redis 端口>'
export PEERGRAB_TEST_DB_PASSWORD='<独立测试 MySQL 密码>'
mvn -Dpeergrab.it=true test
```

当前基线为 **520 项后端测试，0 失败、0 错误、0 跳过；48 个 IT 报表真实执行**（2026-11-23，发布事务修复后；首次改造验收为 485 项/43 IT）。另有 7 项 Python 汇总器校验。测试数量由 [`tools/summarize_tests.py`](tools/summarize_tests.py) 按当前 Maven 模块汇总，严格模式拒绝损坏报告，详见[实施与自查记录](../docs/architecture/传统分层改造实施路线.md#9-全面自查与追加修复)。

在可丢弃的本地演示库上可运行 `python3 bench/scripts/smoke_e2e.py --env-file docker/.env`；脚本验证发布、抢单、结算、退款、仲裁和通知，**会创建任务并改变演示账户余额**。只读资金不变式检查可执行：

```bash
docker compose -f docker/docker-compose.yaml --env-file docker/.env exec -T mysql \
  sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --default-character-set=utf8mb4 -uroot peer_grab' \
  < bench/scripts/verify_fund.sql
```

## 实验记录与边界

以下为 2026-11-06 历史版本的 ECS 记录；本轮架构改造没有复跑该容量评测，当前本地回归见实施记录。

2026-11-06 企业化增强后，在 8 vCPU / 14 GiB 单 ECS 上复测当时版本：S2 走同 VPC 跨机内网（发压机 4C / 目标 8C），S4 仍是同机短批次。旧 2026-11-04 最终评测是改造前基线，旧 `/bench` 路径当前不可复现为 API，旧数字仅作历史参考。

| 场景 | 2026-11-06 结果 | 口径与边界 |
|---|---|---|
| S2 读容量 | **2,600 RPS×60s×3 轮 0 错误**；P50 7.9–9.5ms、P95 74.7–137.4ms、P99 173.5–248.9ms | 同 VPC 跨机内网（发压机 4C / 目标 8C）、10k 热页、Vegeta；发压端 CPU 32–52%；2,800 RPS 60s 仍 100% 但 P99 405ms，为极限探针 |
| S2 多用户 | **100 个不同 JWT：2,600 RPS×60s 0 错误，P99 296.2ms；2,400 P99 103.2ms** | 同 VPC 跨机、100 token；不是单 token 全缓存命中 |
| S4 结算 | **500/64：304.2 TPS、P99 328.6ms、0 错误**；200/32 同机 257.9 TPS、P99 193.7ms | 500/64 走 VPC、64 个独立钱包；准备 57.4s/结算 1.644s；隔离压测配置关闭认证门槛/放宽在途与限流 |
| S5 自动结算 | **1,000 单：P50 10.33s / P95 11.0s / P99 11.06s；1,000/1,000 SETTLED** | Worker 1s 扫描 + 500/批；两批 24.1s 排空 |
| S6 Redis/Broker | Redis 暂停 20s：314 次读 0 错误、P95 13.48ms、P99 512.75ms；Broker 暂停 8s：结算 65.8ms SETTLED、outbox 恢复 SENT | 单节点暂停冒烟；不是 HA |
| S1 同单 | **2,000 线程 1 成功、0 系统错误；DB 名额一致** | 只证明正确性，不是 TPS |
| 旧基线 | 2450 / 218.6 / 387.7 等为 2026-11-04 改造前 | 旧 `/bench` 不可复现为 API；历史参考，不作当前或提升 |

- Hikari/Tomcat 调大在当前企业化代码上没有更好表现，保持默认 Hikari 20 / Tomcat 200；读路径优化方向是查询/缓存（楼栋列表与认证已加短 TTL 缓存）。
- 生产已应用 `SPRING_DATA_REDIS_TIMEOUT=100ms`、`SETTLE_SCAN_INTERVAL_MS=1000`、`SETTLE_SCAN_BATCH_SIZE=500`；其余生产配置未改。
- 边界：S2 是跨 VPC 单接口读热页；S4 是短批次且部分使用隔离压测配置；S5 是单轮到期实验；S6 是单节点暂停冒烟；均不是稳态全站 QPS、HA 或 SLA。
- 复测须按[压测运行手册](bench/README.md)使用独立环境；`bench/runs/20261104-final/` 只保留本轮私有证据。
