# www.peergrab.cn 单机部署

适用 Ubuntu 24.04、4 vCPU / 16 GiB 的 ECS。`docker-compose.prod.yaml` 是独立栈，不与本机的两个 Compose 文件叠加。MySQL、Redis、RocketMQ 和 API 只在 Docker 网络内；前端只绑定 ECS 的 `127.0.0.1:25173`，由宿主 Nginx 对外提供 80/443 和 HTTPS。

## 2026-11-26 启动边界更新

当前 Compose 由一次性 `migrate` 服务执行 Flyway V15，API/Worker 在迁移成功后各自启动；运行进程关闭 Flyway，Worker 不依赖 API 健康状态。部署前需构建同版本镜像；修改共同业务语义需协调停旧启新，不能让不同费率或协议的活跃进程混跑。角色开关、资源限额与验证依据见 [运行边界说明](../../docs/architecture/api-worker-boundaries.md)。此处为部署说明更新，不代表线上已执行升级。

## 1. 准备

- 在阿里云 DNS 为 `peergrab.cn` 和 `www.peergrab.cn` 设置 A 记录，均指向 ECS 当前公网 IP；确认解析生效。根域将跳转到 `www`。
- 安全组和主机防火墙允许 TCP 80/443。管理用 SSH 端口只向可信来源开放。确认 ECS 上 80/443 由宿主 Nginx 监听、25173 尚未占用，且磁盘有足够空间存储镜像和三个数据卷。
- 安装 Docker Engine、Compose v2、Nginx 和 Certbot。已有其他站点时，先备份并按迁移安排处理其服务及虚拟主机，避免重复的 `server_name peergrab.cn`。

在项目的 `peergrab-backend/docker` 目录执行：

```bash
umask 077
{
  printf 'COMPOSE_PROJECT_NAME=peergrab-prod\nPEERGRAB_WEB_PORT=25173\n'
  for key in PEERGRAB_MYSQL_ROOT_PASSWORD PEERGRAB_MYSQL_APP_PASSWORD; do
    printf '%s=%s\n' "$key" "$(openssl rand -hex 24)"
  done
  printf 'PEERGRAB_AUTH_JWT_SECRET=%s\n' "$(openssl rand -hex 48)"
  printf 'PEERGRAB_AUTH_DEMO_PASSWORD_1001=demo1001\n'
  printf 'PEERGRAB_AUTH_DEMO_PASSWORD_2001=demo2001\n'
  printf 'PEERGRAB_AUTH_DEMO_PASSWORD_2002=demo2002\n'
  printf 'PEERGRAB_AUTH_DEMO_PASSWORD_9001=demo9001\n'
  printf 'PEERGRAB_AUTH_DEMO_PASSWORD_9002=demo9002\n'
} > .env.prod
docker compose --env-file .env.prod -f docker-compose.prod.yaml config --quiet
docker compose --env-file .env.prod -f docker-compose.prod.yaml up -d --build
docker compose --env-file .env.prod -f docker-compose.prod.yaml ps
curl -fsS http://127.0.0.1:25173/api/health
```

`.env.prod` 已被 Git 忽略；请私下备份数据库口令和 JWT 密钥，并在保留 MySQL 卷时沿用。JWT 密钥更换会让既有 access token 失效。首次创建卷后才会执行 `init.sql`，重新生成环境文件不会修改库内密码。五个演示口令与前端预填值一致，供任何访客操作：发单人 1001、跑腿者 2001/2002、仲裁员 9001、管理员 9002。所有身份、钱包余额和交易都是公开演示数据，没有真实用户或支付接入。证据文件使用命名卷 `peergrab-files` 挂到 app 容器的 `/data/files`（`PEERGRAB_FILE_STORAGE_DIR`），需纳入备份。

## 2. 签发证书并开放站点

先把仓库中的 `nginx/peergrab-bootstrap.conf` 安装到宿主 Nginx。它只响应 ACME 验证；证书尚未签发时不会开放应用。

```bash
sudo install -d -m 755 /var/www/letsencrypt/.well-known/acme-challenge
sudo install -m 644 nginx/peergrab-bootstrap.conf /etc/nginx/sites-available/peergrab.cn
sudo ln -sfn /etc/nginx/sites-available/peergrab.cn /etc/nginx/sites-enabled/peergrab.cn
sudo nginx -t
sudo systemctl reload nginx
sudo certbot certonly --webroot -w /var/www/letsencrypt \
  -d peergrab.cn -d www.peergrab.cn \
  --email '<你的邮箱>' --agree-tos --no-eff-email
sudo install -m 644 nginx/peergrab.conf /etc/nginx/sites-available/peergrab.cn
sudo install -m 644 nginx/peergrab-default-deny.conf /etc/nginx/sites-available/peergrab-default-deny.conf
sudo ln -sfn /etc/nginx/sites-available/peergrab-default-deny.conf /etc/nginx/sites-enabled/peergrab-default-deny.conf
sudo nginx -t
sudo systemctl reload nginx
```

默认站点拒绝未配置的域名，避免已移除项目的旧 DNS 记录落到 PeerGrab 页面。

将下面的证书续期钩子保存到 `/etc/letsencrypt/renewal-hooks/deploy/reload-nginx.sh`，设为可执行；确认 Certbot 自动续期计时器启用，再运行 `sudo certbot renew --dry-run`。

```sh
#!/bin/sh
systemctl reload nginx
```

如果改了 `PEERGRAB_WEB_PORT`，同步修改 `nginx/peergrab.conf` 中 `peergrab_frontend` 上游的端口。Certbot 的 [webroot 和续期钩子说明](https://eff-certbot.readthedocs.io/en/stable/using.html)可用于核对证书流程。

## 3. 验收与维护

```bash
curl -fsS https://www.peergrab.cn/api/health
curl -I https://www.peergrab.cn/
curl -I https://peergrab.cn/
docker compose --env-file .env.prod -f docker-compose.prod.yaml ps
docker compose --env-file .env.prod -f docker-compose.prod.yaml logs --tail=100 app worker
```

用浏览器检查五个预填演示身份（1001/2001/2002/9001/9002）的登录、任务广场、任务详情和 `wss://www.peergrab.cn/ws`；学生认证与提现审批用 9002 管理员验证。证书须同时匹配根域和 `www`；根域的 HTTP/HTTPS 都应 301 到 `https://www.peergrab.cn`。宿主机 `ss -lntp` 应显示 80/443 对外监听、25173 只监听 `127.0.0.1`；MySQL 3306、Redis 6379、RocketMQ 9876/10911/8081 与 API 8080 不应有宿主机监听。

更新代码前先执行 `./backup-mysql.sh /path/to/private-backups`，在独立 MySQL 容器中试恢复生成的 `peer_grab.sql.gz` 并执行 `bench/scripts/verify_fund.sql`；只看到备份文件存在不等于可恢复。备份目录还包含 `.env.prod` 的私有副本，必须限制访问并复制到 ECS 之外。Redis 中的会话会在丢卷后失效；Broker 丢卷后，任务超时/自动结算由数据库扫描补偿，资金事件的 `SENT` 记录不会因 Broker 丢卷自动重发，故仍需单独备份 Broker store 或对通知做重建。

> **2026-11 起旧卷升级请走 §4（Flyway）；本段及本节以下手工迁移流程是 2026-10 及更早版本的历史记录，保留供审计，不要在新旧卷重复执行。**
>
> 已有数据库卷**不会重跑** `init.sql`。这次版本引入资金事件 outbox、跑腿额度锁、扫描重试表、雪花节点租约、MySQL JWT 会话表和查询索引；必须先停写、备份，再在旧卷上执行迁移，最后启动新镜像。现有 `.env.prod` 还须加入至少 32 字节的 `PEERGRAB_AUTH_JWT_SECRET`（可用 `openssl rand -hex 48` 生成）。生产鉴权从 Redis Session 切换为 MySQL 真值的 JWT 后，旧 Session 不迁移，用户需重新登录：

资金事件从 RocketMQ 事务消息改成 MySQL outbox 后，发送方使用普通消息。新版本使用 `errand-fund-event-v2`（`NORMAL`），保留旧 `errand-fund-event`（`TRANSACTION`）及其 Broker 数据，不能删除旧 Topic 来“改类型”。停写后先检查旧组 `peergrab-fund-event-consumer` 和 `peergrab-fund-event-push` 在旧 Topic 的积压及重试消息，待积压消费完并保存 `consumerProgress`；如旧事件未处理完，应先让旧消费者排空或制定按 `biz_no` 幂等补发方案，再切换。新 `mq-init` 会创建 v2 Topic。启动新 Worker 后，用一笔隔离验收交易核对 `fund_event_outbox.status=SENT`、v2 Topic 消费进度和 `notification`；旧 Topic 留待保存期届满并核对后单独退役。回滚需要恢复旧版本进程与旧消费组位点，保留两代 Topic，不能把 v2 的消费位点套在旧 Topic 上。

迁移会给旧 `LOCKED` 和 `DELIVERED` 任务固化确认、自动结算截止时间，默认窗口分别为 300 和 86400 秒。如果旧环境使用其他窗口，执行 `migrate-runtime.sql` 前须在**同一 MySQL 会话**设置 `@peergrab_confirm_seconds`、`@peergrab_auto_seconds`。应先在恢复副本核对回填任务数和到期行为，再应用于旧卷。

```bash
compose=(docker compose --env-file .env.prod -f docker-compose.prod.yaml)
"${compose[@]}" stop frontend app worker
./backup-mysql.sh /path/to/private-backups
"${compose[@]}" exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-runtime.sql
"${compose[@]}" exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-query-indexes.sql
"${compose[@]}" exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-wallet-per-errand.sql
"${compose[@]}" exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab' < migrate-grab-request-v2.sql
"${compose[@]}" run --rm --no-deps mq-init
"${compose[@]}" up -d --build app worker frontend
"${compose[@]}" ps
```

旧环境使用自定义期限时，将上面执行 `migrate-runtime.sql` 的一行替换为下面的**同一连接输入流**，把秒数换成旧版运行配置值：

```bash
{ printf 'SET @peergrab_confirm_seconds=600; SET @peergrab_auto_seconds=43200;\n'; cat migrate-runtime.sql; } | \
  "${compose[@]}" exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql -uroot peer_grab'
```

重复执行迁移脚本应保持安全；正式执行前仍要在可丢弃的恢复副本上走一遍。停止栈时用 `docker compose ... down`，**不要加 `-v`**。公开演示只使用虚拟资金，压测必须使用独立库和卷。

账户模型迁移：`migrate-wallet-per-errand.sql` 把旧共享 `ESCROW(-1)` 余额迁移到每单 `owner_id=errand_id` 的托管户，并为每单创建佣金户；只处理 `status='HELD'` 的托管单，旧 `-1/-2` 行保留作历史流水归属。新库由 `init.sql` 初始化，不再预置系统户。脚本可重复执行；执行前须停 app/worker、备份，并在恢复副本上先演练；执行后核对 `verify_fund.sql` 的 L1/L2/L3 和一次发布/结算 smoke。

容器就绪检查现在访问内部 `/actuator/health/readiness`：生产 API 核验 MySQL 和雪花节点发号租约，Worker 还核验 Redis、调度心跳及发号租约；公开 `/api/health` 仍只表示进程存活。`/actuator/prometheus` 仅在容器网络内提供，包括 JVM、HTTP、Hikari、`Result.code` 业务结果计数，以及资金 outbox、延迟消息、对账差异和缓存失效失败指标。建议至少告警：就绪失败、资金 outbox 最老 PENDING 持续增长、到期任务处理滞后、对账差异非零，并定期做独立恢复演练，实测记录 RPO/RTO 后再承诺可用性目标。

### 2026-10 升级追加项（历史小节）

> 以下为 2026-10 的手工迁移步骤，已被 2026-11 的 Flyway（§4）取代。`migrate-runtime.sql`、`migrate-query-indexes.sql`、`migrate-wallet-per-errand.sql`、`migrate-grab-request-v2.sql` 仅保留作历史审计/演练材料，**旧卷升级请走 §4，不要重复执行这些脚本**。

本次版本在上述迁移之外还有以下变更，仍需先停写、备份，再按顺序执行：

- `migrate-runtime.sql` 追加 `errand.transfer_count`（本轮连续递补计数，回退后归零，用于修复"达到轮次上限后候选永久失效"）与 9001 仲裁员的零余额 `wallet_account` 行（`INSERT IGNORE`）。后者只保证账户模型一致，仲裁员在应用层已被禁止参与交易。
- `migrate-wallet-per-errand.sql` 为每单托管户/佣金户迁移脚本；已有 HELD 托管单的旧卷必须执行，否则新代码会因每单账户缺失而拒绝结算。
- `migrate-grab-request-v2.sql` 创建 `grab_request`（持久幂等抢单 v2 + Worker 恢复）。**旧卷必须执行**；前端已切 `/grab-v2`，缺表会导致抢单 500、Worker 恢复每轮报错。新卷由 `init.sql` 建表。
- 可选生产加固：设置 `PEERGRAB_INTERNAL_TOKEN`（≥32 字节）后，`/api/internal/**` 除仲裁员 Bearer 外还要求 `X-Internal-Token`；不设置则仍由仲裁员身份与 Nginx 404 兜底。
- `migrate-query-indexes.sql` 追加 5 个索引：`grab_record.idx_runner_errand`、`publish_request.idx_publish_created`、`notification.idx_read_time`、`local_message.idx_status_updated`、`fund_event_outbox.idx_outbox_status_updated`，服务于 runner 任务列表与保留期清理；两个脚本都可重复执行。
- app / worker 容器新增 `TZ=Asia/Shanghai`：`credit.calibration-cron`、`recon.cron`、`retention.cron` 改按东八区解释。升级后须执行 `up -d --build` 重建容器，只重启进程不会更新环境变量。
- Redis 由 `noeviction` 改为 `allkeys-lru`（`--maxmemory 512mb --maxmemory-samples 10`）：缓存、名额、布隆、榜单都可从 MySQL 重建，名额键被淘汰时抢单回退到数据库 CAS。
- 资金事件实时推送并入 worker 的落库消费者，原 `peergrab-fund-event-push` 消费组退役。升级后先确认该组在旧 Topic 的积压已消费完，再删除该组（示例：`sh bin/mqadmin deleteSubscriptionGroup -n <namesrv> -g peergrab-fund-event-push`，以实际集群管理命令为准）；旧 `errand-fund-event` Topic 仍按上文保留期流程单独退役。

## 4. 数据库迁移（Flyway，2026-11 起）

2026-11 企业化增强开始，schema 由 **Flyway** 管理：`peergrab-backend/peergrab-core/src/main/resources/db/migration/V1–V9` 是唯一版本化事实源，`init.sql` 只由 `scripts/generate_init_sql.py` 从 `V1__baseline.sql` 生成。完整规则见 [database-migrations.md](../../docs/architecture/database-migrations.md)。

### 4.1 旧卷升级（已有 23 张表、无 `flyway_schema_history`）

```bash
# 1) 停写并备份（必须验证可恢复，不只看文件存在）
compose=(docker compose --env-file .env.prod -f docker-compose.prod.yaml)
"${compose[@]}" stop frontend app worker
./backup-mysql.sh /path/to/private-backups

# 2) 部署/启动新镜像：app 与 worker 启动时自动 Flyway
"${compose[@]}" up -d --build app worker frontend

# 3) 检查迁移结果
"${compose[@]}" logs --tail=200 app | grep -i "Successfully applied\|Migrating schema"
"${compose[@]}" exec -T mysql sh -c \
  'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --default-character-set=utf8mb4 -uroot peer_grab \
   -e "SELECT installed_rank,version,description,success FROM flyway_schema_history ORDER BY installed_rank"'

# 4) 冒烟：登录、发布、抢单、结算、对账；确认无 failed 记录
```

- 旧卷行为：`baseline-on-migrate=true` + `baseline-version=1` → baseline 到 V1（不重跑 V1），再按顺序执行 V2–V9。
- 多进程同时启动：Flyway 用数据库锁串行执行，后启动的进程等待/跳过已应用版本。
- **失败处理**：停止新镜像、恢复备份；不要手工改 `flyway_schema_history`。修好后重新发布。
- **回滚**：Flyway 只前滚（`clean-disabled=true`，无 down migration）。回滚 = 恢复数据库备份 + 回滚应用版本；旧应用必须兼容新 schema（迁移只做加法）。
- 升级后 `docker/init.sql` 不再需要手工执行；`docker/migrate-*.sql` 是 Flyway 之前的历史脚本，仅供审计，**不要在新旧卷上重复执行**。

### 4.2 文件卷、9002 与追踪开关

- 文件卷：`peergrab-files:/data/files`（app 容器，`PEERGRAB_FILE_STORAGE_DIR=/data/files`）。备份 MySQL 时同时备份该卷；学生认证证件与争议证据都在这里，丢了会破坏认证/仲裁证据链。
- 容器使用非 root 的 `peergrab` 用户。镜像预建并授权 `/data/files`，新命名卷会继承目录所有者。旧版本已经创建的 root 所有卷不会随镜像升级自动改权；升级前备份文件卷，按当前部署的 Compose 项目执行一次 `docker compose --env-file .env.prod -f docker-compose.prod.yaml exec -u 0:0 app sh -c 'chown -R peergrab:peergrab /data/files'`，再以默认用户执行 `docker compose --env-file .env.prod -f docker-compose.prod.yaml exec app sh -c 'test -w /data/files'`。本机完整栈对应替换为其 Compose 文件与环境文件。权限修复只针对本项目文件卷，不删除文件、不修改数据库。
- 管理员：9002（`ADMIN`）用于学生认证审核、提现审批与后台查询；密码放 `.env.prod`（`PEERGRAB_AUTH_DEMO_PASSWORD_9002`），生产必须替换并关闭 demo。
- 链路追踪：默认关闭。叠加 `docker-compose.observability.yaml` 并设置 `PEERGRAB_TRACING_ENABLED=true`、`PEERGRAB_ZIPKIN_ENDPOINT=http://zipkin:9411/api/v2/spans` 打开（app 与 worker 必须同开关，MQ 消费才能串成一条链）。生产 tracing 后端仍未接入。

### 4.3 性能口径覆盖层：tune / scan-only

- `docker-compose.tune.yaml`（生产 tune）：Hikari 50 / Tomcat 400 / Redis 超时 100ms / settle 扫描 1s + 批 500。2026-11-04 最终评测的服务器侧口径以它为准；仓库默认值（Hikari 20 / 200 线程 / 5s + 100）是开发友好值，不是测试口径。
- `docker-compose.scan-only.yaml`：关闭 RocketMQ（`PEERGRAB_MQ_ENABLED=false`），验证超时/自动结算/资金事件完全由本地消息表 + outbox + Worker 扫描兜底；用于故障演练，不是日常生产配置。
- 两个覆盖层的 compose 校验在 CI `compose-config` job 内（`-f docker-compose.tune.yaml config --quiet` / `-f docker-compose.scan-only.yaml config --quiet`）。

## 5. 多主机部署边界

`docker-compose.prod.yaml` 仍是单 ECS 演示栈；同机把 app 扩为两个副本只能缓解进程故障，不能抵御主机或磁盘故障。仓库另提供 [`docker-compose.distributed.yaml`](docker-compose.distributed.yaml)：在至少两台主机分别运行 app、worker 和 frontend，外部负载均衡器只接入健康主机；各主机共用同一个 MySQL 主库、Redis 和 RocketMQ 集群，以及相同 JWT 密钥。所有主机应使用同一提交构建出的镜像摘要。新环境必须先在共享 MySQL 执行迁移，再启动应用。

跨副本任务 ID 由 MySQL 租约分配；WebSocket 事件经 Redis Pub/Sub 分发，客户端定期从 MySQL 补读；Worker 消费与扫描按幂等/领取租约处理。Redis Pub/Sub 本身不存历史，Redis 故障期间实时事件可丢但资金和站内通知仍以 MySQL 为准。外部数据库、缓存、MQ 和负载均衡器的高可用及备份不由这个 Compose 文件创建，实际 RPO/RTO 须在目标环境的故障演练中验证。
