# 发布说明：数据库访问层优化（H2 退役 + MyBatis 全量 + 单 HikariCP）

- 日期：2026-12-14
- 方案：数据库访问层优化方案（H2 退役 + MyBatis 全量 + 单 HikariCP）M0–M10
- 基线：`53b9ba5`

## 1. 变更摘要

- 运行时唯一支持 **MySQL 8**；H2 依赖、代码、配置与测试夹具已全部删除。
- 仓储 SQL 全量迁入 `payroll-common/src/main/resources/mapper/common/*.xml` 与
  `payroll-backend/src/main/resources/mapper/kb/*.xml`，Java 主源码不再内联 SQL（守卫 A = 0）。
- 进程内只保留一个 Spring 管理的 HikariCP 连接池（Bean 名 `payroll-db`），MyBatis、
  事务管理器与 Actuator 指标共用；`PayrollDatabaseDataSource` 适配器已删除。
- 事务统一为 Spring `@Transactional` / `TransactionTemplate`，登记表由
  `TransactionWhitelistTest` 守卫；约束冲突按 `DataIntegrityViolationException` 子类型判断。
- 管理台监控连接指标改为 Boot 自动绑定的 `hikaricp_connections_*{pool="payroll-db"}`，
  原 `payroll_db_connection_acquired_total` 计数已删除；语句/Mapper 指标仍由 `DbMetrics` 提供。
- 仓储实现类去除误导性的 `H2*` 前缀，重命名为 `Jdbc*`；测试夹具统一为
  `MySqlTestDatabase`（每个测试类独立 schema `payroll_t_*`，结束后删库）。

## 2. 破坏性变更（升级前必读）

1. **必须提供 MySQL 8**：`PAYROLL_DB_URL` 必须以 `jdbc:mysql:` 开头，否则启动在建立连接池前
   直接失败，错误信息只列配置键。`SPRING_PROFILES_ACTIVE=` 置空不再回退 H2。
2. **H2 移除**：`com.h2database:h2` 依赖、内联 DDL、`H2*` 仓储、`H2ToMysqlMigration` 与
   `--migrate-to-mysql` 均已在运行时删除（历史版本仍保留在 Git 历史中）。
3. **测试需要 MySQL**：`mvn test` 不再使用内存库，也未配置 `PAYROLL_TEST_MYSQL_*` 时直接失败，
   不再自动跳过。本地/CI 通过 Docker 启动一次性 MySQL 8 测试库。
4. **迁移工具移除**：新版本不能直接读取旧的 `data/payroll.mv.db`；存量 H2 数据必须先由旧版本迁移。
5. **Flyway 迁移只面向 MySQL 8**：新增表结构只允许写
   `payroll-common/src/main/resources/db/migration/common/V{n}__*.sql`。

## 3. 数据迁移步骤（存量 H2 库）

1. 停止所有 Web 与 agent-runtime 实例。
2. 备份 `data/`（至少包含 `data/payroll.mv.db`，同时保留上传文件与技能 blob）。
3. 准备空的 MySQL 8 目标库（或已有 Flyway 历史表的库）；生产账号不要复用测试账号。
4. 使用**旧版本**可执行包执行一次性迁移（目标库为空时直接运行，已有数据时追加 `--force`）：
   `java -Dfile.encoding=UTF-8 -jar <旧版本>/payroll-agent-cli.jar --migrate-to-mysql`
   （环境变量沿用旧版 `PAYROLL_MIGRATE_*`）。
5. 核对关键表行数：旧版工具会逐表比对行数，不一致会立即失败；另抽查用户、工资批次、
   知识库文档等业务表。
6. 使用新版本连接 MySQL 启动，检查 `/actuator/health` 与登录、员工、批次、审批、知识库主链路。
7. 验证通过前保留 `data/` 备份与 MySQL 逻辑备份（`mysqldump`）；确认无误后再按内部保留策略处理。

若生产库早已是 MySQL：跳过 H2 迁移，仅核对 Flyway 版本与备份后直接升级。

## 4. 测试与 CI

```bash
./scripts/test-db-up.sh                    # 启动一次性 MySQL 8 测试库（Docker/WSL）
eval "$(./scripts/test-db-up.sh --env)"    # 导出 PAYROLL_TEST_MYSQL_JDBC/USER/PASSWORD
mvn -o test                                # 全量测试（含 integration）
```

- CI（`.github/workflows/ci.yml`）增加 MySQL 8 与 Redis 7 服务，PR 档运行全部 DB 测试
  （仅排除 `e2e`、`eval`），缓存 Maven 仓库，取消同分支旧任务，后端任务超时 30 分钟。
- 新增/修改测试依赖真实 MySQL，禁止再用 `jdbc:h2:mem:`。

## 5. 观测变化

- 连接池抓取标签：`pool="payroll-db"`；指标族：`hikaricp_connections_*`。
- 运行监控页「连接获取速率」PromQL 已改为 `hikaricp_connections_acquire_seconds_count`。
- 告警/看板若仍引用旧的 `payroll_db_connection_acquired_total`，需同步替换。

## 6. 回滚

- 新版本不支持回退到 H2。需要回退时：停止新版本，恢复旧版本可执行包与 `data/` 备份；
  若已在 MySQL 上产生写入，先用升级前的 `mysqldump` 备份恢复数据库，再评估数据回灌。
- 数据库结构变更全部经由 Flyway 版本化迁移，回滚前请先核对目标版本与备份。
