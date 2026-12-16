# 数据库访问层基线（2026-12）

> 对应方案：`docs/db-access-optimization-plan.md` M0（护栏与基线）。
> 本文记录改造前的数字，供 M2–M9 对比；全部来自本机实测，命令见文末。

## 1. 采集口径

| 项 | 口径 |
| --- | --- |
| 全量测试 | `mvn -o -pl payroll-tests -am test`，基commit `53b9ba5` |
| 静态守卫 | `bash scripts/check-db-guards.sh`（A 内联 SQL / B 建池与 DriverManager / C H2 URL / D `database.connection()`） |
| 池指标 | Spring 上下文（H2 内存库）+ `PrometheusMeterRegistry.scrape()`，标签 `pool="payroll-db"` |
| 取连/语句 | Hikari `hikaricp.connections.acquire` 计时器（M8 起替代 `DbMetrics.connectionAcquired`）、`mapperCalls`、语句样本窗 P95 |
| 工作负载 | 启动迁移与种子 + 20 次顺序取连 + `LlmUsageMapper` 10 次 insert、1 次 find |

说明：当前只有 P0 试点迁移的 `AuditMapper` / `LlmUsageMapper`（6 条语句）接了 MyBatis 探针，
「慢 SQL」按语句 P95 > 50ms 计；其余内联 SQL 随 M2–M5 迁移后进入同一口径。

## 2. 全量测试基线

| 项 | 值 |
| --- | --- |
| 用例数 | 1848 |
| 失败 / 错误 / 跳过 | 0 / 0 / 10 |
| 耗时 | 3:08（含编译） |

## 3. 静态守卫基线（只许降不许升）

| 项 | 基线 |
| --- | --- |
| A 主源码内联 SQL | 41 文件 / 267 条 |
| B `DriverManager` 建连 | 仅 `payroll/db/` 包（过渡期） |
| B `new HikariDataSource` / `new HikariConfig` | 仅 `DataSourceConfiguration` 与 db 过渡工厂 |
| C 主源码 `jdbc:h2:` | 3 文件 / 6 处 |
| D `database.connection()` | 36 文件 / 360 次 |

## 4. 连接池指标基线

启动 + 20 次取连后（H2 内存库，`minimumIdle=2`）：

| 指标（`application="payroll-agent", pool="payroll-db"`） | 值 |
| --- | --- |
| `hikaricp_connections`（总数） | 2 |
| `hikaricp_connections_idle` | 2 |
| `hikaricp_connections_active` | 0 |
| `hikaricp_connections_max` / `_min` | 16 / 2 |
| `hikaricp_connections_pending` / `_timeout_total` | 0 / 0 |
| `hikaricp_connections_acquire_seconds_max` | 27.5 µs |
| `hikaricp_connections_usage_seconds_max` | 22 ms |
| `payroll.db.connection.acquired`（M8 前口径） | 20（探针工作负载） |
| `hikaricp_connections_acquire_seconds_count`（M8 起口径） | 与探针取连次数一致 |

指标名与旧文档的差异：2026-11 版是 `PayrollDatabase` 手工注册的 `hikaricp.connections{pool="payroll-mysql"}`
四个 Gauge；M1 起由 Boot `DataSourcePoolMetricsAutoConfiguration` 自动绑定，指标族变为
`hikaricp_connections_*`，`pool` 标签取 Bean 名 `payroll-db`。

## 5. 语句耗时基线

| 语句 | 样本 | P95 |
| --- | --- | --- |
| `LlmUsageMapper.insert` | 10 | 4.6 ms |
| `LlmUsageMapper.find` | 1 | 26.3 ms（首次执行，含语句编译，冷启动样本） |

慢 SQL（P95 > 50ms）：0 条。

## 6. 复测方法（M9 用同一口径）

```bash
mvn -o -pl payroll-tests -am test                     # 用例数与 0 失败
bash scripts/check-db-guards.sh                       # A/C/D 只降不升
mvn -o -pl payroll-tests -am test -Dtest='HikariMetricsTest' \
  -Dsurefire.failIfNoSpecifiedTests=false             # hikaricp.connections_active{pool="payroll-db"}
```

## 7. M9 验收实测（2026-12-15，分支 `feature/db-access-optimization`）

> 环境：同机对比（Windows 10 主机 + WSL2 Docker 引擎，JDK 17.0.12，离线 Maven）；
> 数值只用于本机前后对比。涉及凭据的脚本均从环境变量 / 临时文件读取，本文不记录任何口令或令牌。

### 7.1 全量测试与静态守卫

全量测试在真实 MySQL 8 上执行两遍（每测试独立 schema），两遍结果一致：

| 运行方式 | 用例 | 失败 | 错误 | 跳过 | 结果 |
| --- | --- | --- | --- | --- | --- |
| 顺序（默认） | 1934 | 0 | 0 | 9 | BUILD SUCCESS |
| 随机顺序（Surefire `runOrder=random`） | 1934 | 0 | 0 | 9 | BUILD SUCCESS |

无跨测试 schema 污染，`0 failures / 0 errors`。`bash scripts/check-db-guards.sh` 全部通过：
A 内联 SQL 0 文件 / 0 条，C 源码 H2 URL 0 文件 / 0 处，D `database.connection` 0 文件 / 0 次，
B 主源码无 `DriverManager`、Hikari 池只由 `DataSourceConfiguration` 创建（基线见 §3，均降至 0）。

### 7.2 启动时间对比（空 MySQL 建库 → 启动就绪）

同一套环境变量（`mysql,redis` profile、MySQL 8、Redis 6379、`PAYROLL_DEFINITIONS_SOURCE=nacos` 等）、
同一台机器，分别用改造前基线包（`53b9ba5`）与当前包对全新空 schema 启动到 `/actuator/health` 为 `UP`：

| 版本 | 启动到 UP | Flyway 已应用版本 | 表数（含 flyway_schema_history） |
| --- | --- | --- | --- |
| M0 基线（`53b9ba5`，V1–V32） | 9,058 ms | 32 条记录（最大版本 32） | 59 |
| M9 最终（本分支） | 9,714 ms | 33 条记录（最大版本 34） | 59（业务表 58） |

比值 9,714 / 9,058 = **1.072×**，低于 1.2×（不劣化 20%）门槛（上限 10,870 ms）。
当前包启动日志确认 MyBatis 启动断言通过（466 条映射语句），`flyway_schema_history` 失败数 0，
`payroll_runs` 的 `send_token` / `send_started_at` 列与 `idx_payroll_runs_send_token` 索引存在；
空库种子完成后登录、`/api/employees` 均 200。

### 7.3 Docker 三镜像 E2E

依赖容器 `payroll-m9-e2e-{mysql,redis,ollama}` + 项目三镜像 `web` / `runtime` / `sandbox`
（`sandbox` 与 `runtime` 走内部 HMAC 签名接口），全新空 schema 启动：

| 项 | 实测 |
| --- | --- |
| web 启动到 UP | 14,464 ms |
| runtime 启动到 UP | 8,167 ms |
| Flyway 记录 / 最大版本 | 33 / 34 |
| 业务表数 | 58 |
| 全链路脚本 | PLAYWRIGHT/HTTP 顺序断言全部通过，`FLOW_STATUS=PASS` |

流程断言（全部通过）：

- 登录 admin 200；创建 HR 审批人 `e2e_approver` 200；`/api/health` 组件 `["db","redis","skills","es"]`、
  模型 `ollama:qwen2.5:3b-instruct`、邮件 `DRY_RUN`。
- 员工 6 人 → 下载导入模板 → 导入 1 人（EMP007）→ 员工 7 人；补录 2026-10 考勤。
- 新建批次 DRAFT → 预览 7 人、实发合计 144,681.06 → 提交 `PENDING_APPROVAL`；
  审批人待办含该批次；发起人自审返回 400；审批人通过 → `APPROVED` → 出账 `FINALIZED`。
- 发送 dry-run 汇总 `total=7 success=6 failure=1`，落库 `status=SENT`、`send_token=m9-e2e-key-1`、
  `send_started_at` / Excel 已写、7 条明细与 7 条投递记录；同批次二次发送返回 409。
- 导出 Excel 200（7,274 字节，ZIP 含 3 个表、`xl/*.xml` 共享字符串含 EMP007）。
- 知识库：建系列 → 上传《年假制度.md》→ 文档 `READY` → 检索命中 1 条、策略 `HYBRID`（VECTOR+BM25）、
  耗时 167 ms；嵌入由 E2E 网络内 Ollama 容器提供（只读挂载本机 `D:\ollma`，模型 `nomic-embed-text` 768 维）。
- runtime `/actuator/health` 200 且内部签名健康接口返回 `UP`；sandbox 签名执行返回 HTTP 200、
  `status=OK`、`exitCode=0`、stdout `skill-run-ok:hello`、耗时 209 ms、产物 sha256 64 位。

### 7.4 并发与幂等用例（MySQL 实测，全量套件中通过）

| 关注点 | 用例 | 断言要点 |
| --- | --- | --- |
| 批次出账 | `PayrollRunServiceTest#finalizeRollsBackStatusWhenCasFails` | 状态 CAS 失败整体回滚，状态与明细都不提交 |
| 发送认领 | `PayrollSendConcurrencyTest`（并发认领 / 重试跳过 / 令牌冲突 / 过期续发） | 并发发送仅一个请求认领成功，邮件网关只收到一轮；不同令牌与 5 分钟内同令牌冲突；超时后可续发 |
| 轮次租约 | `JobLeaseStoreTest`、`JobLeaseMapperTest` | 两节点抢同一任务仅一个成功；接管后原持有者续租 0 行；TTL 由数据库时钟计算；双副本启动任务只执行一次 |
| 轮次并发 | `ChatTurnLifecycleTest` | 围栏令牌并发分配不重复且从 1 递增；同会话并发开启被拒 |
| 幂等键 | `ChatTurnLifecycleTest`（同键重复 / 并发同键） | 相同幂等键复用同一轮次且只落一条用户消息；并发同键最多创建一个轮次并共享 `turnId` |

### 7.5 连接获取与语句耗时对比

`P0MetricsBaselineTest`（MySQL，`rounds=200`，预热 100 轮，4 个单语句 Mapper 方法）：

```
[P0-METRICS] rounds=200 mapperCalls=800 connections=800 connectionsPerCall=1.000
[P0-METRICS] AuditMapper.insert      calls=200 p95us=1517
[P0-METRICS] AuditMapper.find        calls=200 p95us=1548
[P0-METRICS] LlmUsageMapper.insert   calls=200 p95us=1201
[P0-METRICS] LlmUsageMapper.find     calls=200 p95us=1426
```

| 项 | 基线（§4 / §5） | M9 实测 | 比值 |
| --- | --- | --- | --- |
| 每 Mapper 调用取连次数 | 1.000（20 探针 / 20） | 1.000（800 / 800） | 1.000× |
| `LlmUsageMapper.insert` P95 | 4.6 ms（10 样本，含冷启动） | 1.201 ms（200 样本，预热后） | 0.261× |
| `LlmUsageMapper.find` P95 | 26.3 ms（1 样本，冷启动） | 1.426 ms（200 样本，预热后） | 0.054× |

两点均满足 ≤1.2× 门槛且有明显余量。`HikariMetricsTest` 通过：`hikaricp_connections_active` /
`hikaricp_connections_max` 绑定在 `pool="payroll-db"` 标签下、池上限 16，Prometheus 抓取包含
`hikaricp_connections_active` 与 `pool="payroll-db"`。

### 7.6 备份 / 恢复演练

对 E2E 完成后的 `payroll` 库执行 `mysqldump` 恢复到 `payroll_restore`（同实例）：

| 项 | 实测 |
| --- | --- |
| dump 大小 | 121,308 字节 |
| 表数（源 / 目标） | 59 / 59 |
| 逐表行数比对 | 全部一致（`COUNTS_MATCH=YES`，24 张非空表） |
| 恢复后 Flyway | 33 条记录 / 最大版本 34 |
| 恢复后数据 | 员工 7（含 EMP007）、批次 1（`SENT`、`send_token=m9-e2e-key-1`）、KB 系列 1 |

恢复库上启动宿主后端（端口 18082）：启动到 UP 8,072 ms，readiness 200；登录 200，`/api/employees`
返回 7 人含 EMP007，`/api/runs/{id}` 返回 `SENT` / `2026-10`，`/api/kb/series` 返回 1 个含 M9 E2E 的系列。

### 7.7 口径说明

- 启动时间与性能数字均来自同一台机器同一天的空库启动 / 固定负载，只用于前后对比，不作为绝对 SLA。
- 第 5 节基线是冷启动小样本（10 / 1 样本），M9 用预热后的 200 样本复测；即使按更严格的 1.2× 门槛比较也通过。
- Docker E2E 需要真实嵌入服务，故额外起了一个 Ollama 容器以只读方式挂载本机模型目录；
  这是验收脚本的依赖，不是应用运行时的形态变更（部署仍只需 MySQL + Redis + 模型服务，按配置指向即可）。
- 9 个跳过用例沿用基线口径（依赖外部服务 / 环境开关），不属于本次 DB 改造范围。
