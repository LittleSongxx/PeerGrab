<p align="center">
  <img src="docs/assets/logo.svg" alt="PeerGrab" width="88" />
</p>

<h1 align="center">PeerGrab</h1>

<p align="center">
  <b>校园里的 C2C 任务交易与履约平台</b><br/>
  发布任务 → 资金托管 → 抢单履约 → 结算 / 退款 / 仲裁，把一次互助跑成完整交易闭环；含身份/RBAC、学生认证、评价信用、楼栋计价与模拟支付
</p>

<p align="center">
  <img src="https://img.shields.io/badge/Java-21-3776AB?style=flat-square&logo=openjdk&logoColor=white" />
  <img src="https://img.shields.io/badge/Spring%20Boot-3.5-6DB33F?style=flat-square&logo=springboot&logoColor=white" />
  <img src="https://img.shields.io/badge/MySQL-8-4479A1?style=flat-square&logo=mysql&logoColor=white" />
  <img src="https://img.shields.io/badge/Redis-7-DC382D?style=flat-square&logo=redis&logoColor=white" />
  <img src="https://img.shields.io/badge/RocketMQ-5-D77310?style=flat-square" />
  <img src="https://img.shields.io/badge/React-18-61DAFB?style=flat-square&logo=react&logoColor=white" />
  <img src="https://img.shields.io/badge/Docker%20Compose-9%20services-2496ED?style=flat-square&logo=docker&logoColor=white" />
  <img src="https://img.shields.io/badge/tests-504%20passed-2ea44f?style=flat-square" />
</p>

<p align="center">
  <img src="docs/assets/screenshots/square.png" alt="PeerGrab 任务广场" width="100%" />
</p>

---

**PeerGrab 是一个可运行的 C2C 任务交易与履约演示平台。** 发单人发布任务并把赏金托管到平台，跑腿抢单、确认、取货、送达；平台按状态机推进，完成后结算，异常时退款或由仲裁员裁决。发布、资金、异步事件、通知与对账在同一条链路里闭环。

在交易内核之外，本期补齐了企业形态的周边能力：数据库用户 + BCrypt + RBAC、学生认证审核、争议证据与部分分账、双向评价与信用联动、校区楼栋距离计价、模拟支付（充值/提现/冻结）、最小运营后台、Flyway 增量迁移与 Zipkin 链路追踪。所有级别的边界见[决策分级表](docs/architecture/decision-register.md)。

演示站（域名 ICP 备案未完成，暂不保证可访问） · 文档入口：[docs/README.md](docs/README.md) · 快速开始：[↓](#快速开始)

---

## 一场任务如何走完

**① 发布与托管**

填写任务标题、类型和赏金，提交后在同一个数据库事务里完成：任务落库、托管单创建、本任务托管账户开户、发单人扣款、复式分录写入。发单人余额不足时整笔回滚，不会留下半成品任务。

<p align="center">
  <img src="docs/assets/screenshots/publish.png" alt="发布任务" width="100%" />
</p>

**② 抢单与履约**

任务广场展示待抢任务与赏金。多人同时抢一个名额时，先用 Redis Lua 原子预占，再由 MySQL 状态/版本 CAS 与唯一索引最终裁决；Redis 异常时退回数据库裁决。抢中后依次确认、取货、送达，每一步都由后端状态机决定可执行动作。

<p align="center">
  <img src="docs/assets/screenshots/detail.png" alt="任务详情与履约进度" width="100%" />
</p>

**③ 结算、退款与仲裁**

发单人确认完成即结算；取消则原路退款；争议进入仲裁，由仲裁员根据双方证据决定资金去向，支持全额支持跑腿、全额退款与按比例部分分账。资金流水、消息通知、信用分、评价与任务时间线同步更新；结算、退款、仲裁都可重复重试，不会重复入账。

<p align="center">
  <img src="docs/assets/screenshots/arbitration.png" alt="争议仲裁" width="100%" />
</p>

## 能力地图

<table>
<tr>
<td width="50%"><img src="docs/assets/screenshots/wallet.png" /><br/><b>钱包与流水</b> — 托管、结算、退款逐笔记账，余额与流水可对账</td>
<td width="50%"><img src="docs/assets/screenshots/credit.png" /><br/><b>信用分</b> — 成交加分、超时/争议扣分，影响抢单资格与排名</td>
</tr>
<tr>
<td width="50%"><img src="docs/assets/screenshots/notifications.png" /><br/><b>站内消息</b> — 结算、退款、递补结果持久化通知，WebSocket 实时推送</td>
<td width="50%"><img src="docs/assets/screenshots/login.png" /><br/><b>身份与角色</b> — 发单人 / 跑腿 / 仲裁员三端工作台，演示密码一键切换</td>
</tr>
</table>

## 核心设计

| | |
|---|---|
| **发布即托管** | 任务、托管单、账户扣款与复式记账在同一 MySQL 本地事务提交；金额以整数分存储，不引入浮点误差。 |
| **一单一户** | 每个任务拥有独立的托管户与佣金户，把资金锁粒度从“全局系统户”降到任务级；结算、退款、仲裁和批量结算只读写本任务账户。 |
| **抢单防超卖** | Redis Lua 原子预占削峰，MySQL 状态/版本 CAS 与唯一索引最终裁决；Redis 不可用时数据库仍能兜底。 |
| **状态机驱动交互** | 任务模型统一校验状态，后端按状态和身份计算 `availableActions`，前端只渲染后端允许的动作，不另写一套规则。 |
| **持久幂等抢单请求** | 抢单先落 `grab_request`（requestId、payload hash、租约、轮次），同键重放返回同一终态；崩溃后 Worker 按 `grab_record` 复核收敛为成功或过期，不靠猜。 |
| **可靠异步** | 超时递补、自动结算、资金事件先与业务同事务写入本地消息表 / Outbox，再由 Worker 投递或扫描补偿；消费端幂等；重试耗尽进入 DEAD，支持内部查询与人工重放。 |
| **缓存只加速** | 详情读使用 Cache Aside + 逻辑过期 + 互斥回填 + 布隆过滤防穿透；缓存不参与抢单与资金裁决，故障时回源或返回旧值。 |
| **入口预算与内部凭证** | 可信跑腿跨任务/单任务/查询三个 Redis 令牌桶（跨副本共享，Redis 故障 503）；内部运维端点可选 `X-Internal-Token` 第二凭证。 |
| **资金对账** | 后台检查借贷平衡、每单账户快照、托管闭环与冻结快照；结算/退款/充值/提现同一业务号只允许入账一次；资金审计与资金动作同事务写入并按业务号幂等。 |
| **身份与 RBAC** | 数据库用户 + BCrypt 口令 + USER/ARBITRATOR/ADMIN 角色；access 只放前端内存，refresh 走 HttpOnly Cookie，WebSocket 用一次性 ticket；演示账号固定、自助注册可用；仲裁员/管理员禁止参与交易。 |
| **学生认证** | 学生证/GPS 证据上传 → 管理员审核 → 只有认证通过的跑腿才能抢单；认证状态与文件权限独立于交易缓存。 |
| **争议证据与分账** | DISPUTED 生成争议单，双方提交证据，仲裁员支持跑腿/发单人/按比例 SPLIT；部分分账按佣金规则拆分并写仲裁记录。 |
| **评价与信用联动** | 双向评价一人一次；4–5 星 +1、1–2 星 -2、3 星中性；信用事件与评价同事务、30 天校准窗口、幂等业务号。 |
| **位置与计价** | 校区楼栋表 + Haversine 距离 + 楼层/里程规则；服务端报价作为托管金额，客户端不能篡改。 |
| **模拟支付** | 平台户 + 用户户复式记账；充值走 Mock 网关，提现先冻结再管理员审核；真实渠道通过网关接口接入。 |
| **数据库迁移与追踪** | Flyway V1 基线 + V2–V11 增量（V10 补建旧卷 grab_request，V11 审计唯一键与 Outbox 死信字段）；Micrometer Tracing + Brave/Zipkin，HTTP 与 MQ 头传播，Worker 消费链路可见。 |

## 架构

```mermaid
flowchart LR
    U[React / TypeScript] -->|HTTP / WebSocket| P[API Controller]
    P -->|业务调用| S[core Service]
    W[独立 Worker] -->|复用业务代码| S
    S -->|数据访问| D[Repository]
    S -->|外部组件| I[Integration]
    S -->|状态与金额规则| M[Model / Support]
    D -->|本地事务 / CAS| DB[(MySQL)]
    I -->|缓存 / 限流| R[(Redis)]
    I -->|可靠异步| Q[RocketMQ]
    Q -->|消费 / 重试| W
```

API 与 Worker 各自加载同一套 core 业务代码，分别运行自己的线程池和连接池。资金正确性由 MySQL 本地事务、CAS、业务号唯一约束与对账保证；状态规则和金额类型保留为普通 Java 业务对象。ArchUnit 验证 Model、Service、Repository 与 Web 的依赖边界。

```text
peergrab-backend/
├── peergrab-shared/          金额、错误码、ID、消息与实时协议
├── peergrab-core/            Model / Service / Repository / Integration / Support
├── peergrab-bootstrap/       API 启动、Controller、鉴权与 WebSocket
├── peergrab-worker/          消费者、扫描、补偿、自动结算和对账
├── peergrab-bench/           离线压测客户端
├── peergrab-sharding-lab/    离线分片规则实验
└── peergrab-txmsg-lab/       离线事务消息协议实验
peergrab-frontend/
├── src/pages/               用户与运营工作台
├── src/api/                 类型化 API、查询与变更
└── tests/                   mock UI、真实 API 与浏览器验收
```

改造实施与验收见[传统分层改造实施记录](docs/architecture/传统分层改造实施路线.md)。

## 技术栈

| | |
|---|---|
| **后端** | Java 21 · Spring Boot 3.5 · Spring JDBC · JWT · Flyway · BCrypt |
| **数据与消息** | MySQL 8 · Redis 7 · RocketMQ 5 · 本地消息表 / Outbox |
| **前端** | React 18 · TypeScript · Vite 5 · React Router · TanStack Query · WebSocket |
| **可观测性** | Micrometer · Prometheus · Actuator · Micrometer Tracing · Brave · Zipkin |
| **部署** | Docker Compose · Nginx |
| **测试与压测** | JUnit 5 · ArchUnit · Playwright · JMeter 5.6 · Vegeta |

## 快速开始

需要 Docker 与 Compose v2：

```bash
cd peergrab-backend/docker
cp -n .env.example .env
docker compose -f docker-compose.yaml -f docker-compose.full.yaml --env-file .env up -d --build
```

打开 <http://127.0.0.1:25173>。演示身份（密码见 `.env`）：

| 身份 | 账号 | 密码 |
|---|---|---|
| 发单人 | `1001` | `demo1001` |
| 跑腿 | `2001` / `2002` | `demo2001` / `demo2002` |
| 仲裁员 | `9001` | `demo9001` |
| 管理员 | `9002` | `demo9002` |

API 健康检查：<http://127.0.0.1:28080/api/health>。

数据库 schema 由 **Flyway** 管理：新库由 `init.sql` 建 V1 基线后自动执行 V2–V11；已有旧卷启动时会 baseline 到 V1 再执行增量迁移。不要手改 `init.sql`（它由 V1 生成），升级/回滚步骤见[数据库迁移](docs/architecture/database-migrations.md)。

性能口径可用覆盖层显式启用：`docker-compose.tune.yaml`（生产 tune：Hikari 50 / Tomcat 400 / Redis 100ms / settle 1s+500）与 `docker-compose.scan-only.yaml`（关闭 MQ、验证扫描兜底；资金事件通知由 outbox fallback 直接落库）。

## 怎么验证它真的能跑

```bash
# 后端单测（不需要中间件）
cd peergrab-backend && mvn -B -ntp test

# 后端全量：单元 + 真实 MySQL/Redis IT
mvn -B -ntp -Dpeergrab.it=true clean test

# 前端构建 + mock UI 契约回归
cd ../peergrab-frontend
npm ci
npm run build
python3 tests/ui_smoke.py --dist dist

# 真实浏览器链路 / 真实 API+MQ（只连可丢弃隔离栈）
python3 tests/live_smoke.py --base http://127.0.0.1:25173 --api-base http://127.0.0.1:28080
python3 tests/live_api_smoke.py --base http://127.0.0.1:28080 --timeout-flow --auto-settle-flow
# 持久幂等抢单 v2 真实栈验收：发布/抢单/重放/查询/落败/限流
cd ..
python3 peergrab-backend/bench/scripts/verify_grab_v2_live.py --base http://127.0.0.1:28080
```

当前基线：**504 项后端测试，0 失败、0 错误、0 跳过；其中 47 个 IT 报表真实执行**（2026-11-20，自查后执行 `mvn -B -ntp -Dpeergrab.it=true clean package`）。另有 7 项 Python 测试汇总校验。迁移前为 465 项/42 IT，首次改造验收为 485 项/43 IT。数量由 [`tools/summarize_tests.py`](peergrab-backend/tools/summarize_tests.py) 汇总，修复与验证见[实施记录](docs/architecture/传统分层改造实施路线.md#9-全面自查与追加修复)。

## 实测与边界

以下性能数字属于 **2026-11-06 的历史版本**，不作为 2026-11-17 架构改造后的全站容量声明；本轮回归口径见实施记录。

2026-11-06 企业化增强后，在 8 vCPU / 14 GiB 单 ECS 上做了一轮当时版本复测；S2 走两台同 VPC 的**跨机内网**（发压机 4C / 目标 8C），不再受公网流量限制。**旧 2026-11-04 最终评测是改造前基线，旧 `/bench` 路径在当前 Nginx/前端镜像中不可复现为 API，不能与新数字混算或算提升。** 本轮不是全站 SLA；S4/S5 的部分准备步骤使用了隔离压测配置，边界见下表。

| 场景 | 2026-11-06 结果 | 口径与边界 |
|---|---|---|
| S2 读容量 | **2,600 RPS × 60s × 3 轮，三轮 0 错误**；P50 7.9–9.5ms、P95 74.7–137.4ms、P99 173.5–248.9ms | 同 VPC 跨机内网（发压机 4C、目标 8C ECS）、10k PUBLISHED 热页（campus=1、size=20）、Vegeta；0 transport error；发压端 CPU 32–52%。2,800 RPS 60s 仍 100% 但 P99 405ms，属极限探针 |
| S2 多用户 | **100 个不同 JWT：2,600 RPS×60s 0 错误，P99 296.2ms；2,400 RPS P99 103.2ms；2,000 RPS P99 160.1ms** | 同 VPC 跨机、100 个 token、10k 热页；用户目录/JWT 缓存非单 token 全命中 |
| S4 HTTP 结算 | **500 任务 / 64 线程：304.2 TPS、P50 195.0ms、P95 300.6ms、P99 328.6ms、0 错误**；另 200/32 同机 257.9 TPS、P99 193.7ms | 500/64 走 VPC 私网、64 个独立跑腿钱包；准备 57.4s、结算窗口 1.644s；隔离压测配置关闭认证门槛/放宽在途与跑腿限流 |
| S5 自动结算 | **1,000 单、统一到期：P50 10.33s、P95 11.0s、P99 11.06s、max 11.07s；1,000/1,000 SETTLED** | Worker 1s 扫描 + 500/批；到期后 24.1s 全部排空（两批），不是全站 SLA |
| S6 Redis 暂停 | 暂停 20s、314 次详情读：**0 错误、P50 9.63ms、P95 13.48ms、P99 512.75ms** | 默认 Redis 超时 500ms；JWT 走 MySQL；不是 HA |
| S6 Broker 暂停 | 暂停约 8s：结算 **65.8ms** 返回 HTTP 200、DB SETTLED；恢复后 outbox SENT | 单笔冒烟；不是持续积压/HA |
| S1 同单尖峰 | **2,000 虚拟线程同抢 1 名额：1 成功、0 系统错误；DB 名额/记录一致** | 只证明零超卖与状态机正确性；不是 TPS |
| 旧基线 | 2,450 RPS / 218.6 / 387.7 TPS 等为 **2026-11-04 改造前** | 旧 `/bench` 路径当前不可复现为 API；仅历史参考，不得声明为当前 HEAD 或算提升 |

- **Hikari/Tomcat 调参**：本轮企业化代码默认 Hikari 20 / Tomcat 200 下 S2 表现优于 Hikari 50 / Tomcat 400 的试验；当前瓶颈不是连接数，保持默认。楼栋列表与学生认证查询已加短 TTL 缓存。
- **旧口径已退役**：500 RPS / 269,608 请求、100–120 TPS、45.7→17.3s、18,000 发布/30min、单跑腿 90.2/77.4 TPS 等，不再作为当前数字。
- **当时版本的正确性复验**：`PublishIdempotencyIT` 1/1、`SettleConcurrencyIT` 2/2 通过；12 并发、200 线程同单、500 任务三层对账仍成立。
- **边界**：S2 是跨 VPC 单接口读热页；S4 是短批次且部分使用隔离压测配置；S5 是单轮到到期实验；S6 是单节点暂停冒烟；均不是稳态全站 QPS、HA 或 SLA。2,600 是已验证档位，2,800 已接近极限，不能外推。

## 这个仓库里没有什么

- **没有真实支付/托管资质**：全程虚拟资金，不接真实支付渠道，不构成二清或持牌托管能力。
- **没有生产级高可用**：单机 MySQL / Redis / RocketMQ 演示栈，没有多可用区、跨城容灾和长期稳定性验证。
- **没有真实支付/实名/对象存储**：支付、文件、学生认证都走模拟/本地适配器，真实渠道未接。
- **没有独立运营后台产品化**：只有最小审核/对账/outbox 管理端点，不含完整运营工作台。
- **没有微服务/K8s/分片运行链路**：保持模块化单体与单机 Compose；分片与事务消息只在离线 lab。
- **没有密钥**：`.env` 与任何口令都不进版本控制；仓库只保留 `.env.example`。
- **没有生产运营后台**：当前聚焦交易、资金、异步和前端工作台，运营/风控/清结算后台不在范围内。

## 工程文档

- 文档唯一入口：[docs/README.md](docs/README.md)
- 组件分级与对外表述边界：[decision-register](docs/architecture/decision-register.md)
- 设计基准与取舍：[design-benchmark](docs/architecture/design-benchmark.md)
- 数据库 schema 版本化与升级：[database-migrations](docs/architecture/database-migrations.md)
- 账户拓扑与迁移：[wallet-account-topology](docs/architecture/wallet-account-topology.md)
- 工程演进与踩坑：[design-evolution](docs/engineering/design-evolution.md)
- 压测方法论与最终报告：[benchmark/methodology](docs/benchmark/methodology.md) · [最终评测](peergrab-backend/bench/reports/peergrab-current/report-20261104-final.md)

## 截图

所有页面截图都在 [`docs/assets/screenshots/`](docs/assets/screenshots/)：桌面 1440×900，包含登录、广场、发布、详情、钱包、信用、消息、仲裁；另有三张 390×844 移动端截图。
