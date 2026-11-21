# 数据库迁移（Flyway）

## 1. 单一事实来源

- **Flyway 是 schema 的唯一版本化事实源**：`peergrab-backend/peergrab-core/src/main/resources/db/migration/`。
- `peergrab-backend/docker/init.sql` 只由 `scripts/generate_init_sql.py` 从 `V1__baseline.sql` 生成，供 Docker MySQL 初始化与集成测试建基线；**不要手改 init.sql**。
- 门禁：`python3 scripts/generate_init_sql.py --check`，CI docs/schema 检查会执行。

## 2. 当前版本

| 版本 | 内容 | 说明 |
| --- | --- | --- |
| V1 | 原始 23 张表 + 演示钱包 seed | 与旧 `init.sql` 等价的不可变基线 |
| V2 | 身份/RBAC/学生认证/文件元数据 | 演示用户 1001/2001/2002/9001/9002 + 角色 |
| V3 | 争议单/证据/裁决记录 | 仲裁证据链 |
| V4 | 双向评价 | `review` + app_user 评分聚合列 |
| V5 | 校区楼栋/计价规则 + errand 位置字段 | 距离/楼层报价 |
| V6 | 充值单/提现单/冻结记录 + 平台户 | Mock 支付 |
| V7 | 候选队列持久化 | DB 权威，Redis 可选 |
| V8 | 订单级账户归档 | 控制 wallet_account 行数 |
| V9 | 后台操作审计 | admin_audit_log |
| V10 | 旧卷 grab_request 补建 | V1 基线里的 P13 表在旧卷 baseline 时未执行；`CREATE TABLE IF NOT EXISTS` 修复 Worker 恢复扫描与 `/grab-v2` |
| V11 | 审计幂等 + 资金 Outbox 死信字段 | `fund_audit_log` 增加 `(biz_no, action)` 唯一键并清理历史重复；`fund_event_outbox` 增加 `last_error`、`dead_at` 与 DEAD 查询索引 |

## 3. 启动行为

`peergrab-bootstrap` 与 `peergrab-worker` 都配置了：

```yaml
spring.flyway:
  enabled: true
  locations: classpath:db/migration
  baseline-on-migrate: true
  baseline-version: 1
  validate-on-migrate: true
  clean-disabled: true
```

- **新库**（空 schema）：执行 V1 再执行 V2+。
- **旧卷**（已有 23 张表、无 `flyway_schema_history`）：baseline 到 V1，再执行 V2+；**不会重跑 V1**。因此 V1 里新增的表必须另建补建迁移：V10 就是 `grab_request` 的补建；部署后必须用 `SHOW TABLES LIKE 'grab_request'` 验证。
- **迁移 owner**：只允许 API 进程执行 Flyway；worker 的 `spring.flyway.enabled=false`，compose 中 worker 等 app healthy 后再启动，避免两个进程在空库上并发建 history/交错版本。
- **不要多进程同时迁移**：worker 已禁用 Flyway；只由 API 进程执行，避免空库上并发建 history/交错版本。
- **已有库的旧卷**必须备份；Flyway 只做前滚，不做自动回滚（`clean-disabled`）。

## 4. 新增迁移规则

1. 文件命名 `V{n}__{short_description}.sql`，版本号连续递增，禁止修改已应用文件。**V1 不可变**：V1 里新增的表/列不能让旧卷 baseline 跳过，必须新增 Vn 补建迁移。
2. 只做加法：新表/新列/新索引/seed；删除列、改类型必须先做兼容迁移并单独评审。
3. 金额用 `BIGINT` 分；时间用 `DATETIME(3)`；不加外键（沿用项目约定，应用层约束 + 唯一索引兜底）。
4. Seed 用 `INSERT IGNORE`/幂等写法；演示数据必须能重复执行不报错。
5. 迁移里不要写业务逻辑；复杂回填放到 Worker/一次性脚本并在文档记录。
6. 新增迁移后运行 `scripts/generate_init_sql.py`（若修改 V1 才需要）与 `--check`。

## 5. 升级/回滚流程（ECS）

1. 停写（停 app/worker），`./backup-mysql.sh` 备份并验证可恢复。
2. 部署新镜像；先启动 app 触发 Flyway，worker 等 app healthy 后再启动；观察日志 `Successfully applied N migrations`。
3. 跑 smoke：登录、发布、`/grab-v2` 抢单、结算、对账；检查 `flyway_schema_history` 无 failed 记录，并确认 `grab_request` 表存在。
4. 失败：停止新镜像，恢复备份；不要手工改 `flyway_schema_history`，确认修复后重新发布。
5. 回滚应用版本不回滚数据库：旧应用必须兼容新 schema（加列/加表默认兼容；不做破坏性变更）。

## 6. 本地/CI 命令

```bash
# 校验 init.sql 与 V1 一致
python3 scripts/generate_init_sql.py --check

# 集成测试：启动 MySQL(init.sql 基线) + Redis 后运行，Spring 启动时自动 Flyway
cd peergrab-backend
mvn -B -ntp -Dpeergrab.it=true test

# 查看已应用版本
mysql -h 127.0.0.1 -P 13307 -uroot -p peer_grab \
  -e "SELECT installed_rank,version,description,success FROM flyway_schema_history ORDER BY installed_rank"
```

## 7. 与旧手工迁移脚本的关系

`docker/migrate-*.sql` 是 Flyway 引入前的历史脚本，已由 V1 基线 + V2+ 迁移取代；旧卷升级请走 Flyway，不要重复执行这些脚本。保留文件仅供审计/历史对照，后续可删除。

**V10 事故记录**：旧卷 baseline 到 V1 时不会执行 V1；`grab_request` 被加在 V1 中，旧库因此缺表，Worker 恢复扫描与 `/grab-v2` 报错。V10 用 `CREATE TABLE IF NOT EXISTS` 补建，生产已验证 Flyway latest=10、Worker 无报错、`/grab-v2` 返回 200。后续禁止把新表只加进 V1。

**V11 说明**：审计日志改为资金事务内写入（`MANDATORY`），所以给 `fund_audit_log` 补 `(biz_no, action)` 唯一键；迁移先按该键去重，避免旧数据阻塞唯一索引。资金事件 outbox 增加 DEAD 字段后，Worker 重试耗尽不再无限 PENDING，DEAD 需通过内部运维端点人工 replay。

## 8. 证据

- 迁移文件：`peergrab-backend/peergrab-core/src/main/resources/db/migration/`
- 生成脚本：`scripts/generate_init_sql.py`
- 配置：`peergrab-bootstrap/src/main/resources/application.yaml`、`peergrab-worker/src/main/resources/application.yaml`
- 历史手工脚本：`peergrab-backend/docker/migrate-*.sql`