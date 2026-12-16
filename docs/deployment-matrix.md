# 部署矩阵（D3 / M3、C4-D7）

> 生产唯一形态：`prod` profile + MySQL + Redis + Nacos + 外部 ES/嵌入 + `PAYROLL_SECRET_KEY`。
> 启动期由 `TopologyGuard` 校验；默认 `payroll.guard.strict=warn` 只告警，切 `fail` 后缺项即停止启动。
> 本文是允许组合与验收命令的唯一出处。

## 1. 三档部署

| 档位 | 激活方式 | 数据库 | Redis | ES / 嵌入 | Nacos | 凭证密钥 | 适用 |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 单机演示 | 默认（无 profile 或 `mysql`） | 本机 MySQL | 可无 | 可无（HASH 降级） | 可无 | 可无 | 本机开发、评审演示 |
| 单机演练 | 默认 + `payroll.guard.strict=fail` | 按所填配置校验 | 按所填配置校验 | 按所填配置校验 | 按所填配置校验 | 按所填配置校验 | 上线前演练 fail 档 |
| 集群生产 | `prod` + `PAYROLL_NODE_ROLE=web/runtime` | MySQL | 必须 | 必须为 http(s) 服务 | 必须 | 必须 | 多 Web / 多 runtime |

`prod` 通过 profile group 自动拉起 `mysql,redis`，不要手工再写 `--spring.profiles.active=prod,mysql,redis`。
`prod` 固定 `payroll.deployment.mode=cluster`，且禁止 `PAYROLL_NODE_ROLE=all`。

单机（`deployment.mode=single`）不校验生产组合（DB/Redis/Nacos/ES/凭证密钥），只保留管理员口令、
内部调用密钥与解析密钥三项检查；`node-role=all` 在单机只记 WARN，在 cluster 直接报错。

## 2. 守卫行为

`TopologyGuard` 启动时一次收集全部问题，再按 `payroll.guard.strict` 处理：

- `warn`（默认，过渡一个版本）：输出一条 `启动拓扑校验发现 N 项问题` 的 WARN，进程继续启动；
- `fail`：同一份清单以 ERROR 输出并抛异常，进程不进入服务态。

错误只说明「未配置 / 为默认值 / 不满足要求」，不回显任何取值。

以下组合会被判为问题：

- 生产拓扑（cluster 或 prod 时校验）：
  - 数据源为空或数据库 URL 非 `jdbc:mysql:`（非 MySQL URL 在任何档位启动即失败）；
  - 未激活 Redis（`spring.data.redis.host` 为空）；
  - Nacos 关闭或地址为空；
  - `payroll.kb.es-enabled=false`，或 ES / 嵌入地址不是 `http(s)://`；
  - 未设置 `PAYROLL_SECRET_KEY`（或不是 Base64 的 32 字节）；
- 全档位：
  - `payroll.auth.admin-password` 为空或仍为默认 `admin123`；
  - web/all 节点 `payroll.internal.token`（`PAYROLL_AGENT_RUNTIME_TOKEN`）为空；
  - `payroll.kb.parse.mode=remote` 时 web/all 节点 `payroll.kb.parse.token`（`PAYROLL_PARSE_TOKEN`）为空；
- 拓扑：
  - `prod` + `payroll.deployment.mode=single`；
  - cluster + `payroll.node-role=all`；
  - single + `payroll.node-role=all`：仅 WARN。

## 3. 环境变量清单（prod）

| 变量 | 必填 | 说明 |
| --- | --- | --- |
| `SPRING_PROFILES_ACTIVE` | 是 | 固定 `prod` |
| `PAYROLL_DB_URL` | 是 | MySQL JDBC URL，必须以 `jdbc:mysql:` 开头 |
| `PAYROLL_DB_USER` / `PAYROLL_DB_PASSWORD` | 是 | 由部署环境注入，不写入仓库 |
| `PAYROLL_REDIS_HOST` / `PAYROLL_REDIS_PORT` | 是 | Redis 地址 |
| `PAYROLL_NACOS_ENABLED` | 是 | `true` |
| `PAYROLL_NACOS_SERVER` | 是 | Nacos 地址，可带 `/nacos` 上下文 |
| `PAYROLL_KB_ES_URL` / `PAYROLL_MEMORY_ES_URL` | 是 | 外部 ES 地址 |
| `PAYROLL_KB_ES_ENABLED` | 是 | `true` |
| `OLLAMA_BASE_URL` | 是 | 嵌入服务地址（http(s)） |
| `PAYROLL_SECRET_KEY` | 是 | Base64 的 32 字节 AES 主密钥 |
| `PAYROLL_ADMIN_PASSWORD` | 是 | 不得为默认 `admin123` |
| `PAYROLL_AGENT_RUNTIME_TOKEN` | 是 | Web 与 runtime 共享的 HMAC 密钥（web/all 节点必填） |
| `PAYROLL_PARSE_TOKEN` | remote 必填 | Web 调用 parser 的内部密钥 |
| `PAYROLL_DEPLOYMENT_MODE` | 是 | `cluster` |
| `PAYROLL_NODE_ROLE` | 是 | `web` 或 `runtime`（禁止 `all`） |
| `PAYROLL_GUARD_STRICT` | 否 | `warn`（默认）或 `fail` |
| `PAYROLL_SERVER_ADDRESS` | 否 | prod 默认 `0.0.0.0` |
| `PAYROLL_MCP_SERVERS` | 否 | MCP 服务 JSON 数组；runtime 建连、Web 校验声明与下发下拉，两节点需一致 |
| `PAYROLL_MCP_SCOPE` | 否 | `global`（默认）或 `declared`：只有声明了 MCP 的智能体可见对应服务 |
| `PAYROLL_AGENT_OWNER_GUARD` | 否 | `off`（默认）/ `observe` / `enforce`：私有智能体属主写保护 |
| `PAYROLL_PROMPT_OVERRIDE_ENABLED` | 否 | `true` 时启用提示词覆盖；默认 `false`，运行期只读 classpath 基线 |
| `PAYROLL_PROMPT_OVERRIDE_ROLLOUT` | 否 | `off`（默认）/ `all` / `percent:<0-100>`：本实例是否加载覆盖快照 |
| `PAYROLL_PROMPT_OVERRIDE_TUNABLE_KEYS` | 否 | 逗号分隔的可覆盖提示词键；为空时全部不可覆盖（唯一白名单来源） |
| `PAYROLL_PROMPT_OVERRIDE_INSTANCE_ID` | 否 | 灰度落桶用的实例标识；留空回落主机名，多实例部署应显式设置 |
| `PAYROLL_SKILL_PUBLISH_APPROVAL` | 否 | `on` 时技能保存先暂存待审、复核通过才生效；默认 `off`（提交即生效） |
| `PAYROLL_CONFIG_INVALIDATION_ENABLED` | 否 | `true`（默认）多节点经 Redis 频道广播配置变更即时失效本地快照；无 Redis 时自动退化为空实现 |
| `PAYROLL_CHAT_DEFINITION_DRIFT` | 否 | 绑定智能体定义变更后的处理：`notice`（默认，保留上下文并提示）/ `reset`（重置会话上下文）/ `off`（不检测） |
| `PAYROLL_AGENT_WARMUP_ENABLED` | 否 | `true` 时启动后异步为在线单兵智能体预建共享 Team；默认 `false` |
| `PAYROLL_AGENT_WARMUP_MAX` | 否 | 预热数量上限，默认 `8`，代码硬顶 `32`（避免占满 64 项智能体缓存） |
| `PAYROLL_OPS_METRICS_ENABLED` | 否 | `true` 时开放运行监控页（`ops:read`）；须同时配置 `PAYROLL_PROMETHEUS_URL`，否则启动校验失败 |
| `PAYROLL_PROMETHEUS_URL` | 否 | 外部 Prometheus 基址；Prometheus 需抓取 Web/runtime 的 `/actuator/prometheus` 并用 `job` 区分角色 |
| `PAYROLL_PROMETHEUS_TOKEN` | 否 | 可选 Bearer Token，仅写入查询请求头，不落日志 |

### 3.1 可选：OTel 链路上报（G5）

默认不启用。镜像与 `pom.xml` 均不改动，由部署侧用 `-javaagent` 挂 OTel Java Agent；
未挂载时 `GlobalOpenTelemetry` 是 no-op，span 不出进程。**仅生产/预发启用，本地开发不要挂**
（启动会 +1–2s，且本项目 Debug 启动本就脆弱）。

| 变量 | 必填 | 说明 |
| --- | --- | --- |
| `OTEL_AGENT_JAR` | 是 | 宿主机 `opentelemetry-javaagent.jar` 绝对路径，只读挂到容器 `/opt/otel/` |
| `OTEL_EXPORTER_OTLP_ENDPOINT` | 是 | OTLP 采集端地址（如 `http://collector:4317`） |
| `OTEL_EXPORTER_OTLP_PROTOCOL` | 否 | 默认 `grpc` |
| `OTEL_TRACES_SAMPLER` | 否 | 固定 `parentbased_traceidratio` |
| `OTEL_TRACES_SAMPLER_ARG` | 否 | 生产 `0.01`（默认），预发 `1.0` |
| `OTEL_BSP_MAX_QUEUE_SIZE` | 否 | `2048`；队列满即丢 span，不阻塞业务线程 |

启用方式（在 prod 覆盖上再叠一层，移除本文件即回 no-op）：

```bash
OTEL_AGENT_JAR=/opt/otel/opentelemetry-javaagent.jar \
OTEL_EXPORTER_OTLP_ENDPOINT=http://collector:4317 \
PAYROLL_SECRET_KEY=<base64-32B> docker compose \
  -f docker/docker-compose.yml -f docker/docker-compose.prod.yml \
  -f docker/docker-compose.otel.yml up -d --build
```

清单（逐条核对）：仅生产/预发叠加；JDBC/Logback/ES 等噪声 instrumentation 关闭，只留自定义
`gen_ai.*` span；采样率按 1% → 10% → 100% 阶梯放大；后台看不到 span 时先查 agent 启动日志，
失败即移除本覆盖文件回到 no-op。

## 4. 验收

```bash
SPRING_PROFILES_ACTIVE=prod \
PAYROLL_DEPLOYMENT_MODE=cluster PAYROLL_NODE_ROLE=web \
PAYROLL_ADMIN_PASSWORD=<non-default> \
PAYROLL_SECRET_KEY=<base64-32B> \
PAYROLL_NACOS_ENABLED=true PAYROLL_NACOS_SERVER=http://127.0.0.1:8848 \
java -jar payroll-backend/target/payroll-backend-exec.jar
curl -s http://127.0.0.1:8080/actuator/health
```

- `PAYROLL_GUARD_STRICT=warn`：缺项只输出 WARN 并启动成功，核对清单后补齐；
- `PAYROLL_GUARD_STRICT=fail`：缺少任一必填项即启动失败，日志为一条带编号清单；
- 全配置：启动成功，`/actuator/health` 为 `UP`，readiness 只包含 DB + Redis（ES/Nacos 不进摘流）。

集群示例（覆盖演示 compose，不改变默认档）：

```bash
PAYROLL_SECRET_KEY=<base64-32B> docker compose \
  -f docker/docker-compose.yml -f docker/docker-compose.prod.yml up -d --build
```

## 5. 回滚

- 守卫阻断启动：`PAYROLL_GUARD_STRICT=warn` 后重启。
- 单机生产回滚到演示档：去掉 `SPRING_PROFILES_ACTIVE=prod`，恢复默认 profile（仍连接 MySQL）；本地 `data/` 保留，不在回滚中删除。
- 集群回滚：先 `docker compose ... down`，再以原演示 compose 启动；MySQL/Redis 卷保留。
- `TopologyGuard` 只读环境，不写库，回滚无需数据修复。
