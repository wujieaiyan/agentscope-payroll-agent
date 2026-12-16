---
name: payroll-db-migration
description: 新增或修改数据库表、列、索引、约束，或改 MyBatis 仓储/SQL 时使用。只维护一份 MySQL 8 Flyway 迁移（db/migration/common），SQL 写在 mapper XML，连接来自单一 payroll-db Hikari 池；版本号按合并顺序取，DDL 必须可重放，并在 DdlSyntaxTest 真实 MySQL 上验证。
---

# 数据库迁移与仓储

## 适用场景

- 加表 / 加列 / 加索引 / 加唯一约束；
- 给已有表补默认值或回填历史数据；
- 新增或修改 MyBatis Mapper / XML / 仓储实现；
- 排查「新库能起、老库起不来」「H2 时代的旧迁移在 MySQL 8 失败」。

## 铁律

1. **只有一份迁移目录**：`payroll-common/src/main/resources/db/migration/common/V{n}__描述.sql`。
   运行时只支持 MySQL 8；禁止内联 DDL，也禁止在 Java 里 `CREATE TABLE`。
2. **只增不改**：已合并的迁移文件一个字都不能改（Flyway 校验和会失败）。改结构 = 新增一个版本。
3. **版本号按合并顺序取**：先 `ls db/migration/common | sort -V | tail -1` 看当前最大值，再 +1。
   不要按需求文档的工作流编号排序——低版本后到会让 Flyway 乱序失败。
4. **DDL 在 MySQL 上非事务**：脚本中途失败会留下半套结构，必须能安全重跑。

## 步骤

### 1. 写迁移

```sql
-- V{n}__add_xxx.sql
-- 说明：为什么加（不是做了什么）
CREATE TABLE IF NOT EXISTS xxx (...);
-- 已有表加索引：先查存在性，避免重跑失败
```

- 只写 MySQL 8 语法；JSON 列用 `JSON`，长文本用 `LONGTEXT`。
- 索引与唯一键命名带表名前缀，便于排障。
- 大表加索引用可重入写法（`information_schema.statistics` 预检），不要 26 条裸 `CREATE INDEX` 一把梭。

### 2. 接存储层

- SQL 全部写入 `classpath*:mapper/**/*.xml`，参数用 `#{...}` 占位符，禁止 Java 字符串内联 SQL；
- 连接只来自 `DataSourceConfiguration` 的单一 `payroll-db` Hikari 池，禁止自建 `DataSource` / `DriverManager`；
- 多表写入在 store 方法加 `@Transactional` 并同步 `TransactionRegistry` 与 `TransactionWhitelistTest`；
- 改 Mapper 增删语句后同步 `MappedStatementVerifier.EXPECTED_STATEMENTS`，并跑 `MapperXmlParseTest`、`MapperSqlGuardTest`、`scripts/check-db-guards.sh`。

### 3. 数据回填

- 单独一个可重跑的作业，带 `dryRun` 计数；
- 回填前留快照表或导出文件；
- 回填幂等：`INSERT ... ON DUPLICATE KEY UPDATE`；时间字段由库时钟写入（`CURRENT_TIMESTAMP`），不要应用侧写入。

### 4. 测试

```bash
./scripts/test-db-up.sh
eval "$(./scripts/test-db-up.sh --env)"
mvn -o -pl payroll-tests -am test -Dtest=DdlSyntaxTest -Dsurefire.failIfNoSpecifiedTests=false
```

- 无 `PAYROLL_TEST_MYSQL_*` 时触库测试会**硬失败**——没有 MySQL 不等于通过。
- 补一条 MySQL 行为测试（写入 → 读回 → 字段类型/精度正确）。

## 检查表

- [ ] 新文件是 `V{n+1}`，没有改动任何历史迁移。
- [ ] 索引/约束可重跑（有存在性预检或 `IF NOT EXISTS`）。
- [ ] 列类型为 MySQL 8 合法类型，金额列是 `DECIMAL(18,2)` 级别而不是 `DOUBLE`。
- [ ] 新表有主键、`created_at`，必要的唯一键。
- [ ] 新 SQL 在 mapper XML 中；`db-guard` 守卫保持全零。
- [ ] `DdlSyntaxTest` 与相关仓储/集成测试在真实 MySQL 上跑过一次。
- [ ] `docs/architecture.md` 或对应规格的表清单已回写。

## 反例

- 在 `PayrollDatabase` 或任意 Java 类里拼 `"SELECT ..."` / `CREATE TABLE`。
- 在迁移里写 H2 专有语法或依赖 H2 兼容差异。
- 给已有大表加索引时直接 `CREATE INDEX`，失败后靠 `flyway repair` 手抠。
