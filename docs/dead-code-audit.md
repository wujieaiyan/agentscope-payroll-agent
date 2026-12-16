# 死代码与公共件审计（M8）

- 基线：`53b9ba5`；审计日期：2026-12-14；范围：主源码、测试源码、脚本、Docker、配置与当前面向文档。
- 方法：`jdeps --multi-release 17 -summary`（各模块 `target/classes` + 聚合依赖 classpath）+ 全仓标识符引用扫描（Java/XML/YML/MD/SH/MJS 等）+ Maven 依赖树核对。
- 结论：**只列不改**。公共 API、Spring Bean、反射/配置加载类（Controller、Service、Configuration、Mapper 接口、`@ConfigurationProperties`、Skill/Agent 定义等）即使外部引用为 0 也不自动删除。

## 1. Java 类型零引用扫描

对 `*/src/main/java/**/*.java` 的全部顶层 class / interface / enum / record 在全仓文本中做标识符引用计数（排除声明文件自身）：

- 外部引用为 0 的顶层类型：**0 个**。
- `jdeps` 结果中无 `org.h2` / `com.h2database` 引用；`pom.xml` 与 `mvn dependency:tree -Dincludes=com.h2database:h2` 均无 H2 依赖。

## 2. 候选清单（只列不改，需人工确认后另批处理）

| # | 候选 | 位置 | 证据 | 建议 |
| --- | --- | --- | --- | --- |
| 1 | H2 画像基线 SQL | `scripts/profile-baseline-h2.sql` | 仅 `docs/profile-baseline.md` 引用；运行时已只支持 MySQL | 删除脚本并同步该文档（属 M10 文档同步） |
| 2 | 备份脚本 H2 分支 | `scripts/backup.sh` `H2_FILE` 相关行（注释、第 44–48 行） | H2 运行时已移除，`H2_FILE` 无调用方 | 删除分支，仅保留 MySQL 逻辑 |
| 3 | 画像基线文档 H2 章节 | `docs/profile-baseline.md` 第 8、33–42、57、61 行 | 描述 `data/payroll.mv.db` 与 `org.h2.tools.RunScript` | 删除 H2 用法，仅留 MySQL |
| 4 | 恢复手册 H2 章节 | `docs/restore-runbook.md` 第 3、11、40、85–92 行 | `§5 H2 恢复` 与 H2 部署/备份说明已不可执行 | 删除 H2 章节与提示 |
| 5 | 迁移 SQL 中的 H2 注释 | `payroll-common/src/main/resources/db/migration/common/V*.sql` | 历史注释；Flyway checksum 包含文件内容 | **不修改**，避免破坏已迁移库的校验和 |
| 6 | 历史规格/基线中的 H2 记录 | `docs/user-profile-memory-spec.md`、`docs/user-profile-memory-e2e.md`、`docs/perf-baseline-2026-12.md` | 历史规格与 M0 基线快照，属于留档证据 | 保留为历史记录，不删 |
| 7 | 旧连接指标文档描述 | `docs/mybatis-migration-prd.md` 第 359 行、`docs/ops-monitoring-ui-spec.md` 第 50 行 | `DbMetrics.connectionAcquiredCount()` 已在 M8 删除，改由 Hikari `hikaricp.connections.acquire` 计时器承担；MyBatis Mapper/语句指标仍由 `DbMetrics` + `MybatisMetricsInterceptor` 使用 | 保留历史 PRD；当前面向的监控规格在 M10 同步口径 |
| 8 | 护栏脚本中的 H2 检查 | `scripts/check-db-guards.sh` C 项 | 防回归守卫，当前计数 0 | 保留，非死代码 |
| 9 | `PayrollDatabase` 静态工厂 | `payroll-common/.../db/PayrollDatabase.java` `open/openDefault/createPool/close` | 供非 Spring 测试（`MySqlTestDatabase`、`SchemaMigrationTest` 等）与 CLI 入口使用；Spring 容器走 `fromDataSource` + `DataSourceConfiguration` 单池 | 保留；容器装配路径不用静态池 |
| 10 | `DbMetrics` | `payroll-common/.../db/DbMetrics.java` | Spring 手动连接池计数方法已删；Mapper 调用次数与语句耗时仍被 `MybatisMetricsInterceptor`、`P0MetricsBaselineTest` 使用 | 保留 |
| 11 | `H2` 术语残留（测试说明） | `payroll-tests/AGENTS.md` 第 36 行 | 属于「不要写 `jdbc:h2:mem:`」的反例提示 | 保留 |

已在本批清理、因此不在候选内的项：

- `PayrollDatabaseDataSource`、`H2ToMysqlMigration` 已删除；`PayrollDatabase.connection()` 已删除。
- 12 个 `H2*` 仓储与 9 个 `H2*` 测试已改名为领域名（`Jdbc*` / 对应测试名）。
- 当前面向文档/技能（`README.md`、`docs/architecture.md`、`payroll-common/AGENTS.md`、`.qoder/skills/*` 等）已改为 MySQL 8 + MyBatis + 单 Hikari 池表述。

## 3. 公共件提取调研（按「≥3 处使用且明确重复」门槛）

### XML 片段

- 40 个 Mapper XML 中已有 33 个本地 `<sql id="...">` 列清单片段（按表/视图区分，如 `definitionColumns`、`publishRequestJoins`）。
- `<sql id="filters">` 仅 `AuditMapper.xml` 一处，且只在该 Mapper 内被 2 条查询复用；不存在跨 Mapper 复用 ≥3 次。
- `<sql id="page">` 不存在；分页均为各 Mapper 的 `LIMIT #{limit} [OFFSET #{offset}]`。
- 结论：**不新增跨 Mapper 提取**，保持每表本地片段。

### `PageQuery` 与分页上限

- 现有 28 处 `LIMIT #{limit}` + 1 处 `LIMIT #{limit} OFFSET #{offset}`；`PageQuery` 在仓库中不存在。
- 各 Store 对 limit 的夹取不一致：`JdbcAgentTeamStore` 上限 500、`KbDocumentService` 上限 200、`KbTaskStore` 分别 500/200/2000/1000，其余仅 `Math.max(1, limit)`。
- 统一记录与上限会改变现有调用方可见的截断行为，与 M8「行为零变化」冲突；本批不提取，登记为后续独立批次（需先确认上限策略）。

### JSON 列与 `JsonTypeHandler`

- JSON 列分布远超 3 个 Mapper，但映射均为 `javaType="java.lang.String"`，由 Store 通过 `JsonSupport` 转换；`JsonSupport` 被 55 个主源码文件使用，不存在统一目标记录类型。
- 结论：继续使用 `JsonSupport`，不新增 `JsonTypeHandler`。

### 时间源统一

- 全仓扫描 `CURRENT_TIMESTAMP` / `TIMESTAMPADD`：
  - 数据库时钟且表内一致：`employee_binding`、`job_lease`、`skill_definition`、`skill_version`、`skill_resource`、`skill_publish_request`、`skill_creation_origin`。
  - 应用侧传入时钟且表内一致：其余约 30 个 Mapper。
  - 唯一混用表：`chat_action_proposals`（`ActionProposalMapper` 各写入传 `#{createdAt}` / `#{now}`，而 `RetentionMapper.expirePendingProposals` 写 `expires_at = CURRENT_TIMESTAMP`）。
- 处理：将 `RetentionMapper.expirePendingProposals` 改为传入 `#{now}`（由 `RetentionService` 的同一 `now` 提供），与同表其他写入统一为应用侧时钟；Mapper 接口、Store 与调用方同步调整。其余表保持原时间源不变，确保行为零变化；新表要求整表只选一种来源。

## 4. 复核命令

```bash
bash scripts/check-db-guards.sh
/d/tools/apache-maven-3.6.3/bin/mvn -o -pl payroll-tests -am test   # 需先 scripts/test-db-up.sh
```

## 5. 行数变化统计（基线 53b9ba5 → 当前工作区，含未提交改动）

统计口径：跟踪文件 + 未跟踪文件（排除 `target/` 与 `.gitignore`）；基线用 `git show 53b9ba5:<path>` 读取。内容 diff 使用 `git diff --ignore-cr-at-eol` 以剔除 CRLF/LF 整文件换行噪声。

| 类别 | 文件数（基线→当前） | 总行数（基线→当前） | 行数变化 | 内容 diff（+新增 / -删除 / 净） |
| --- | --- | --- | --- | --- |
| 主源码 Java | 609 → 650 | 112,246 → 112,145 | **-101** | +12,827 / -13,248 / **-421**（135 文件） |
| 测试 Java | 316 → 335 | 62,688 → 66,121 | +3,433 | — |
| Mapper XML | 2 → 37 | 141 → 4,859 | +4,718 | — |
| Flyway 迁移 SQL | 32 → 32 | 1,017 → 1,017 | 0 | — |

说明：
- 主源码 Java 净变化远小于方案预估的「净减 6k–9k 行」：MyBatis 迁移同时引入了 `Mapper` 接口、参数 record/DTO、`MybatisMetricsInterceptor`、`MySqlTestDatabase` 等支撑代码，且原 H2 仓储本身多依赖共享 `PayrollDatabase` 工具，删减基数有限。测试 Java 因 9 个测试重命名与 MySQL 隔离 schema、启动守卫等新增测试而增加。
- Mapper XML 增加 4,718 行，高于方案预估的「2k–3k 行」，主要原因是 40 个 Mapper XML 均为显式列清单与多数据库方言收敛后的完整 SQL，而非共享片段抽取（见第 3 节门槛结论）。
- 未跟踪 Java 文件（7 个，共 725 行）：`StartupGuard` 29、`DemoDataSeeder` 206、`DemoDataSeederMapper` 85、`StartupGuardTest` 32、`MySqlTestDatabaseTest` 100、`MySqlTestDatabase` 258、`MySqlTestDatabaseCleanupExtension` 16；未跟踪 `DemoDataSeederMapper.xml` 92 行。
