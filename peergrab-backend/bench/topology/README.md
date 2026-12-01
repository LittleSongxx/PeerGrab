# API / Worker 边界验证

本目录的测试启动器只用于隔离环境，不进入生产 Jar。

TopologyHarness 保持 API 和 Worker 的业务代码、Spring 配置及连接池相同，分别在一个 JVM 或两个 JVM 中运行。对照控制总 CPU 配额、容器内存上限与 Java 堆上限；同时执行真实对账查询和**合成的短命内存分配负载**。后者用于观察共享堆的影响，不代表线上真实维护任务的分配速率。

验证包含独立迁移、两个 Worker 的竞争与角色关闭、运行时业务配置漂移拒绝、Worker 停止后的持久事件恢复，以及混合负载下的 API 延迟。结果只适用于记录的机器、数据量与测试窗口，不能替代生产容量测试。

代码变更后先执行项目单元/集成测试，再运行本目录脚本；脚本仅使用标记为 org.peergrab.test.disposable=true 的专用 MySQL/Redis。不得指向演示或生产数据。

## 运行

先构建 `mvn -pl peergrab-bootstrap,peergrab-worker -am -DskipTests package`。在 Linux/WSL 中准备带 `org.peergrab.test.disposable=true` 标签的专用 MySQL 和 Redis；MySQL 需使用 Asia/Shanghai 时区。脚本会创建唯一 schema 与 Docker 网络，绝不清空已有 schema；测试容器在 finally 中移除，专用中间件由调用者管理。

```bash
python3 bench/topology/run_topology.py --output /tmp/peergrab-topology-check \
  --mysql-container YOUR_DISPOSABLE_MYSQL --redis-container YOUR_DISPOSABLE_REDIS \
  --seconds 30 --mq-blackhole
```

口令从 PEERGRAB_TEST_DB_PASSWORD 读取（默认仅为本机测试占位值）；Docker socket 可由 PEERGRAB_DOCKER_HOST 指定。API/Worker 本机端口 18280–18284 必须空闲。脚本使用缓存/可拉取的 eclipse-temurin:21-jre-alpine 与 python:3.11-slim 镜像，并用本机 Java 21 编译测试启动器。`--skip-bench` 仅跳过四轮性能对照，保留功能/故障验证。`--mq-blackhole` 添加 TCP 无响应的 MQ 故障检查。

结果 JSON、每个进程日志与独立迁移日志写入 output；任何 HTTP/业务错误使测量失败，不会将失败请求计为成功吞吐。首轮正式记录见 [2026-11-26 验证报告](../../../docs/benchmark/api-worker-validation-20261126.md)。
