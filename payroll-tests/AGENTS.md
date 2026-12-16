# payroll-tests

## 职责

跨模块集成测试、端到端测试、架构规则测试。**本仓库全部测试都集中在这里**（其余模块没有 `src/test`），所以「改 common 只跑相关单测」这件事在这里做不到——只能按类名定向跑。

## 分组（Surefire `@Tag`）

| 标签 | 含义 | 何时跑 |
| --- | --- | --- |
| 无标签 | 纯单测，不碰数据库 + 桩 | PR 默认跑 |
| `integration` | 所有触库测试：`*WebTest` 或仓储测试，连接真实 MySQL 测试库，每用例独立 schema `payroll_t_*` | PR 默认跑（CI 启 MySQL/Redis 服务） |
| `e2e` | 真模型/真链路（`Dev*E2eTest`） | 本地或夜间 |
| `eval` | 检索/路由效果评估（`KbRoutingEvalTest`） | 改了路由或检索时 |

CI 的 PR 档：`mvn -B -ntp -DexcludedGroups=e2e,eval test`（integration 也在 PR 跑，CI 提供 MySQL 8 + Redis 7 服务）。全量档：`mvn -B -ntp test`。

## 目录约定

```
payroll-tests/src/test/java/io/agentscope/examples/payroll/
├── *WebTest.java            # 接口层集成测试（@Tag("integration")）
├── config/  db/  service/   # 按被测模块分子包
├── kb/  chat/  skill/  team/  profile/  router/
├── devteam/                 # 场景包
└── ArchitectureRulesTest    # ArchUnit 包边界规则（改包名/依赖方向必跑）
```

命名与被测类一致；`@DisplayName` 用中文写「行为」而不是「方法名」。

## 写测试的规则

1. Web 测试统一 `@SpringBootTest(webEnvironment=RANDOM_PORT)`，数据库用 `MySqlTestDatabase.createSchema(...)` 在静态初始化建独立 schema、`@AfterAll` 删库（`@DynamicPropertySource` 注入 `payroll.db.url`）；认证默认关掉，需要时 `registry.add("payroll.auth.enabled", () -> "true")`。
2. **只连测试 MySQL（`PAYROLL_TEST_MYSQL_*`，由 `scripts/test-db-up.sh` 提供），不要指向部门库或其它真实环境；Redis/ES 仍用桩**。
   所有触库测试都必须带 `@Tag("integration")`；`MySqlTestDatabase` 在环境变量缺失时硬失败（`Assumptions` 跳过已移除）——**无 MySQL 则测试失败，跳过不等于通过**。
   非 Spring 测试用 `MySqlTestDatabase.openDatabase(prefix)`（JUnit 扩展自动清理）或 `open(prefix)`，不要再写 `jdbc:h2:mem:`。
3. 每条 P0/P1 修复都要有一条「把修复删掉就会红」的用例，不能只测当前实现。
4. 断言金额用 `BigDecimal` 字符串比较，不要 `double`。
5. 新测试文件放在与被测模块对应的子包，不要全堆在根目录。

## 定向执行

```bash
mvn -o -pl payroll-tests -am test -Dtest=LlmUsageStoreTest \
    -Dsurefire.failIfNoSpecifiedTests=false
```

`-am` 会让无匹配测试的模块也进构建，**不加 `failIfNoSpecifiedTests=false` 会报 "No tests matching pattern"**。

运行前先起测试库并导出变量：

```bash
./scripts/test-db-up.sh
eval "$(./scripts/test-db-up.sh --env)"
```

## 坑

- 全量 `mvn -o test` 是唯一能发现 ArchUnit 违规的方式；改包结构后必须跑。
- 集成测试直接跑 MySQL 8（每用例独立 schema），不再有 H2 方言差异；注意 MySQL `TIMESTAMP` 默认秒级精度，断言时间往返时要截断到秒。
- 跑完全量套件后不应残留 `payroll_t_%` schema；残留说明清理路径失效。
- 测试数量基线会变（历史上 668 ~ 985 都出现过），汇报时以当次实际输出为准，不要引用旧数字。
