# 数据库访问层基线（2026-12）

> 对应方案：`docs/db-access-optimization-plan.md` M0（护栏与基线）。
> 本文记录改造前的数字，供 M2–M9 对比；全部来自本机实测，命令见文末。

## 1. 采集口径

| 项 | 口径 |
| --- | --- |
| 全量测试 | `mvn -o -pl payroll-tests -am test`，基commit `53b9ba5` |
| 静态守卫 | `bash scripts/check-db-guards.sh`（A 内联 SQL / B 建池与 DriverManager / C H2 URL / D `database.connection()`） |
| 池指标 | Spring 上下文（H2 内存库）+ `PrometheusMeterRegistry.scrape()`，标签 `pool="payroll-db"` |
| 取连/语句 | `DbMetrics`（`connectionAcquired`、`mapperCalls`、语句样本窗 P95） |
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
| `payroll.db.connection.acquired` | 20（探针工作负载） |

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
