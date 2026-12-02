# 技能与智能体治理规格（残留项收口）

| 项目 | 内容 |
| --- | --- |
| 版本 | v0.3 |
| 日期 | 2026-12-01 |
| 状态 | 已落地：批次 A（G1/G3）、B（G2）、C（G4）默认关闭、行为同今日；批次 D（G5）记录型闸门 + 部署侧可选挂载；批次 E（全量回归与文档回写）已完成——全量单元套件 1635/0/0/6，`package` 通过，前端 build + vitest 45/45 |
| 依据 | [`architecture-review-2026-11-27.md`](architecture-review-2026-11-27.md) §8.3 残留五项 |
| 适用模块 | `payroll-common`、`payroll-agent`、`payroll-backend`、`payroll-tests`、`docker/`、`frontend/` |

> **前置结论（必须先读）**：S1–S5 已于 2026-11-28 落地（`docs/architecture-review-2026-11-27.md:271-289`），
> 本规格**不重复 S1–S5**，只收口 §8.3（`docs/architecture-review-2026-11-27.md:310-316`）剩余的
> 五项，以及 §8.3 末段点名的提示词版本化、eval 闸门质量、OTel exporter 三项边界。
> 任何以「补齐 S1–S5」为由的改动，先退回 §8.1 逐条核对，不要在本规格里重开。

---

## 1. 背景与目标

### 1.1 背景

§8.3 给出的判定是：仅做 S1–S5 时「符合主流 Agent 平台架构实践」，但**供应链与租户隔离不达标**。
要在企业内部达到「内部企业平台档完整达标」（`docs/architecture-review-2026-11-27.md:320-322`），
还缺五项。这五项的共同特征是：**都不在智能体运行时主链路上**，因此可以在不影响对话可用性的前提下分批灰度。

### 1.2 目标（可证伪）

| 编号 | 目标 | 验收口径 |
| --- | --- | --- |
| G1 | MCP 服务从「全局环境变量」收敛为「按智能体声明」 | 智能体 A 声明 `hr` 服务、智能体 B 未声明时，B 的 `toolkit` 中不得出现 `hr` 的任何工具；开关关闭时行为与今天完全一致 |
| G2 | 提示词具备版本、灰度（实例级）、回滚、审计、热生效 | 管理员可对白名单提示词发布覆盖版本，按实例灰度，保存后不重启即在轮询周期内生效，一键回退；未覆盖时与 classpath 基线逐字节一致 |
| G3 | `visibility` 语义收敛为真实可执行的访问控制 | `PRIVATE` 智能体的改、删、激活只允许属主与管理角色；文档中不再宣称「对话隔离」 |
| G4 | 技能发布从「覆盖写」改为「提交—复核—生效」 | 开启复核后，提交人无法自行使其生效；生效动作单独留审计，且审批通过后运行期无需重启即生效 |
| G5 | 链路 span 可真正上报；发布前有可执行的 eval 阈值判读 | 部署侧配置 OTLP 端点后可在后端看到 `gen_ai.*` span；eval 以 `@Tag("eval")` 运行、做阈值断言并落库结果（含与上次运行的差值），且**永不进入**在线保存路径 |

### 1.3 非目标

见 §2.2 不做清单。本规格的隐含约束：**不改变对话主链路的可用性契约**——任何一项出问题，
都能通过一个配置开关回到今天的行为，不需要回滚代码（代码回滚只作为兜底）。

---

## 2. 范围

### 2.1 做

| 项 | 内容 | 变更级别 |
| --- | --- | --- |
| G1 | `AgentDefinition` 增加 `mcpServers`；工厂按声明过滤；写入口校验 | L1 + L2 |
| G2 | 新表 `prompt_definition` / `prompt_version`；运行期覆盖解析器；管理接口与页面 | L1 + L2 + L3（V26） |
| G3 | `PRIVATE` 智能体属主写保护；文档纠正 `visibility` 语义 | L1 + L2 |
| G4 | 新表 `skill_publish_request`；暂存写入；提交/复核/驳回/撤回接口 | L1 + L2 + L3（V27） |
| G5 | OTel Java Agent 装配（部署侧）；新表 `agent_eval_run`；eval 用例与只读接口 | L1 + L2 + L3（V28） |

### 2.2 不做（连同理由，避免反复讨论）

| 不做项 | 理由 |
| --- | --- |
| 工具实现 MCP-native 化（§8.3-1） | 需要把 `PayrollTools` 与 8 个内置工具拆成独立 MCP Server 进程，涉及部署拓扑与调用链重写，属三轮量级；本规格只解决「谁能用哪些 MCP 服务」，不解决「工具是否经 MCP 暴露」 |
| 业务多租户 / 行级隔离（§8.3-5） | Nacos `tenant` 是命名空间语义（`NacosConfigClient.java:102`），改造为业务租户需要全库加 `tenant_id` 并改所有 SQL 与缓存键，与「单租户内部平台」当前定位不符 |
| 密码学签名 / 来源证明（Sigstore 等） | 需要密钥管理 + 离线仓库新增依赖，与 `mvn -o` 离线构建约束冲突；只有开放外部技能市场时才有收益。本规格用 `content_hash` + 审批人 + 审计构成内部来源证明 |
| 会话级智能体绑定（真对话隔离） | 当前活跃智能体是**全局单值**（`NacosRuntimeSettings.java:100-103`），改成按会话绑定会改变「全站一个核算智能体」的产品语义，是独立一轮（见 D4） |
| 按用户 ID 灰度提示词（真·按请求覆盖） | 需按请求解析提示词，并重构「按定义缓存智能体」（缓存键会含用户），与全站共享实例冲突；本规格只做实例级灰度，用户级列为独立立项（见 D8） |
| 提示词全文检索 / 富文本编辑 | 提示词是工程资产不是文档资产，编辑器保持纯文本 + 版本 diff 即可 |
| 在线 eval 触发接口 | 会让管理台保存动作产生模型调用与 token 成本，且破坏保存路径的离线确定性；eval 只通过测试标签运行（见 D7 与 §4.5） |

---

## 3. 现状（带证据）

### 3.1 G1：MCP 是全局环境配置

三处装配都直接读环境变量，与智能体定义无关：

- `payroll-agent/src/main/java/io/agentscope/examples/payroll/agent/PayrollAgentFactory.java:584`
- `payroll-agent/src/main/java/io/agentscope/examples/payroll/agent/PayrollAgentFactory.java:666`
- `payroll-agent/src/main/java/io/agentscope/examples/payroll/agent/PayrollAgentFactory.java:819`
- `payroll-agent/src/main/java/io/agentscope/payroll/runtime/PayrollAgentConfiguration.java:99`（`ToolSafety` 的只读分类表）

`McpServerConfig.fromEnvironment()` 只认单个环境变量 `PAYROLL_MCP_SERVERS`，解析结果被原样注册进每个 `toolkit`。
S1 的声明式白名单只覆盖内置工具（`PayrollAgentFactory.java:905-921` 的 `allowedTools`/`declaredTools`），
MCP 维度没有任何过滤。

### 3.2 G2：提示词只有 classpath 一种来源

`PromptLibrary` 从 classpath `prompts/` 读文件并**永久缓存**（`payroll-agent/src/main/java/io/agentscope/examples/payroll/agent/PromptLibrary.java:22`、`:27-29`），
文件缺失直接抛异常（`PromptLibrary.java:35`），没有任何版本、开关、回滚能力。
生产调用 24 处横跨 4 个生产文件（`PayrollAgentFactory` 17、`AgentRouter` 5、`TeamIntentExtractor` 1、`TeamLlmClient` 1），
另测试 7 处，共 31 处；**这 24 处全部是 `static final` 字段初始化，在类加载期解析一次，不存在按请求调用**。
**这决定了方案形态：必须保留静态 `PromptLibrary.get(String)` 签名，否则改动面会扩散到 24 处生产调用。**
**直接后果：常量在类初始化时固化，覆盖版本无法在不重启的情况下生效——G2 必须把这 24 处字段改为惰性访问器（签名不变），否则 §7.2 的「不重启热生效」验收无法通过。**

### 3.3 G3：可见性只做列表过滤

- 列表过滤：`payroll-backend/src/main/java/io/agentscope/examples/payroll/web/AgentAdminController.java:160-161`
- 激活时只校验 `ONLINE` 与 `PUBLIC`，**不校验属主**：`payroll-common/src/main/java/io/agentscope/examples/payroll/skill/NacosAgentRegistry.java:209-214`
- `PUT /api/agents/{id}/active` 的权限只有 `AGENT_MANAGE`（`AgentAdminController.java:206`），任何持该权限者可激活任意公开智能体
- 对话侧没有「按用户选智能体」的入口：活跃智能体是全局单值（`NacosRuntimeSettings.java:100-103`），`ChatSessionController` 中无 `agentId` 引用

结论：`PRIVATE` 今天既不是对话隔离，也不是写保护——它是纯展示语义。这是本规格要收口的核心事实。

### 3.4 G4：技能发布是写透

保存路径在一个事务里同时追加版本行并前移指针：

- 追加 `skill_version`：`payroll-common/src/main/java/io/agentscope/examples/payroll/skill/JdbcSkillStore.java:138`
- 前移 `current_version_id`：`JdbcSkillStore.java:254-257`
- 指针列定义：`payroll-common/src/main/resources/db/migration/common/V22__skill_definition.sql:23`
- 版本唯一键：`V22__skill_definition.sql:44`

`JdbcSkillStore.java:851-867` 只回填 `provenance`（谁创建、谁更新），没有 approval 状态。
回滚能力已有（`JdbcSkillStore.java:1040`），但回滚是「事后纠偏」，不是「事前拦截」。

### 3.5 G5：span 能产出但不上报；eval 只有裸标签

- `GenAiTelemetry` 只取 `GlobalOpenTelemetry.getTracer(...)`（`payroll-agent/src/main/java/io/agentscope/examples/payroll/agent/GenAiTelemetry.java:48`），
  依赖只有 `opentelemetry-api`——未装 SDK 时是 no-op，span 不会离开进程。
- eval 用例已存在并带标签（`SemanticThresholdEvalTest.java`、`KbRoutingEvalTest.java`），
  CI 也是用 `-DexcludedGroups=integration,e2e,eval` 把它们排除在 PR 门禁外（`.github/workflows/ci.yml:22`），
  但**没有任何结果落库**，闸门「跑了」与「跑出什么」之间没有闭环。

---

## 4. 方案设计

### 4.0 设计总原则（决定后续所有取舍）

1. **代码上线 ≠ 能力生效。** 每个能力都有一个配置开关，默认值等于今天的行为。上线批次只改代码，生效是独立的 L2 变更（见 §9.1）。
2. **调用契约不变，仅做机械解耦。** 加字段用兼容构造器（49 处 `new AgentDefinition(` 零改动）；`PromptLibrary.get(String)` 签名不变，但 24 处 `static final` 字段改为惰性访问器——这是「保存后不重启即生效」的前提（§4.2）。
3. **新表只增不改。** 三个迁移只 `CREATE TABLE IF NOT EXISTS`，不 `ALTER` 任何既有表——零锁表风险，回滚只需「不启用」。
4. **闸门不联网。** 保存路径（智能体上线、技能发布）永远不产生模型调用；eval 是测试期行为。

### 4.1 G1：MCP 作用域降到 per-agent

**数据模型**：`AgentDefinition` 增加第 15 个组件 `List<String> mcpServers`，并新增一个「14 参 → 15 参」的转发构造器。

- 现状：14 个组件（`payroll-common/src/main/java/io/agentscope/examples/payroll/domain/AgentDefinition.java:12-26`），
  已有 3 个兼容构造器（`AgentDefinition.java:47`、`:79`、`:110`），
  全仓 `new AgentDefinition(` 共 49 处。
- **兼容构造器只保证「编译不红」，不保证「字段不丢」**。有 6 处必须显式处理（3 处是「重建」+ 3 处是内置演示字面量），
  其中 3 处重建若沿用 14 参构造器，用户提交的 `mcpServers` 会被静默清空——这是本项最容易漏的坑：
  - `payroll-backend/src/main/java/io/agentscope/examples/payroll/web/AgentAdminController.java:421-436`（`validate()`，**必须**透传 `input.mcpServers()`）
  - `payroll-common/src/main/java/io/agentscope/examples/payroll/skill/NacosAgentRegistry.java:295`（更新分支，按 `keepToolsWhenEmpty` 同款语义「未提交则保留已有」）
  - `NacosAgentRegistry.java:322`（新增分支，直接透传）
  - `NacosAgentRegistry.java:637`、`:650`、`:663`（内置演示智能体字面量，保持空声明，不动）
  - 其余 43 处是一次性构造（测试、种子数据），走兼容构造器即可
- 实施纪律：改完后用 `grep -rn "new AgentDefinition(" --include=*.java . | grep -v target` 复验，
  **凡是把 `input.` / `existing.` 字段转发进去的构造点，都必须补 `mcpServers` 参数**。
- 校验：新增 `normalizeMcpServers(...)`，去重保序并拒绝内置工具名（`BuiltinToolCatalog` 里的名字不是 MCP 服务名）；
  未知服务名按 D1 的结论处理。

**运行期接缝**：在 `PayrollAgentFactory` 的 MCP 注册处做一次过滤，纯函数、易测：

```
List<McpServerConfig> visible = McpScopeFilter.visible(agent, McpServerConfig.fromEnvironment(), scope);
McpToolRegistrar.registerAll(toolkit, visible, ...);
```

- `scope=global`（默认）：直接返回全量 `fromEnvironment()`，与今天逐字节等价。
- `scope=declared`：只保留 `agent.mcpServers()` 中包含的服务；空声明 = 该智能体无 MCP 工具。
- **`ToolSafety` 不参与过滤**（`PayrollAgentConfiguration.java:99`）：它是一张「工具→读写」的分类表，不是授权表，取并集是安全方向（多判读、不少判读）。

**为什么不动 `McpServerConfig`**：服务定义（地址、传输、密钥头）属于部署配置，不属于智能体定义；塞进数据库会把凭证卷进 `agent_version` 的 `payload_json`，违反「凭证只从环境/运行配置读取」的红线。

**灰度/回滚**：`payroll.mcp.scope` 默认 `global`。要区分两类变更：

- **改某个智能体的 `mcpServers`**：是数据，随定义快照生效，**不需要重启**；但必须把 `agent.mcpServers()`
  加进智能体缓存签名（`definitionSignature` 在 `PayrollAgentFactory.java:433` 已拼 id/name/description/skillIds/capabilities/tools/model/skillFingerprint，独缺 `mcpServers`），
  否则改了声明仍命中旧实例。
- **改全局 `payroll.mcp.scope`**：是进程级开关，**需要重启** runtime。这也是止血动作的耗时来源（§9.6）。

### 4.2 G2：提示词版本化、灰度、回滚

**分层（D3）**：提示词分 `LOCKED` / `TUNABLE` 两档，只有 `TUNABLE` 允许运行期覆盖。
`LOCKED` 仍是代码资产，改动必须走代码评审——这条直接对应用户既有的「prompt 只放 `resources/prompts/*.md`」约束，
本规格不推翻它，而是给「运营需要快速调语气」的那一小撮提示词开一个受控口子。

**档位的唯一来源是配置**：`payroll.prompt.override.tunable-keys` 是白名单，不在库表里再存一份 `tier` 列——
两处各存一份必然漂移（库里改了、配置没改，或反之）。白名单外的键，即使库里有覆盖行也**不生效**，
这保证了「撤回某个提示词的可调权限」只需改配置、无需删数据。

**数据模型**（V26，见 §4.6）：`prompt_definition`（键、基线路径与哈希、当前版本指针、revision）
+ `prompt_version`（正文追加、内容哈希、变更备注；灰度按实例配置判定，不落库）。结构与 `skill_definition`/`skill_version` 同构
（`V22__skill_definition.sql:9-47`），复用团队已熟悉的「只前移指针」回滚模型。

**漂移检测的边界**：`baseline_hash` 只在「该键首次创建覆盖行」时记录 classpath 基线指纹，
因此漂移告警只覆盖**已被覆盖过**的键。未被覆盖的键始终直接读 classpath，不存在漂移。

**运行期接缝（关键）**：`PromptLibrary.get(String)` 签名不变，内部从「类加载期常量」改为**可热替换快照**，
启动时由 runtime 注入（与 `PayrollAgentFactory.configureModels(...)` 在 `PayrollAgentConfiguration.java:105-115` 的静态注入同构）：

```
PromptLibrary.installSnapshot(snapshot);   // 不可变 Map<key, body>；null 表示只用 classpath 基线
```

- **快照热替换**：轮询器检测 `prompt_definition` 指纹（`key:current_version_id` 的哈希）变化后整体替换快照，
  复用技能目录失效的同一条通道与间隔（`application-common.yml:157-159` 的 `payroll.skills.invalidation.poll-ms`，默认 15s）。
- **解除常量固化**：24 处调用点（§3.2）从 `static final String X = PromptLibrary.get(k)` 改为惰性访问器
  `private static String x() { return PromptLibrary.get(k); }`。签名与调用语义不变，属机械改动；否则快照替换后仍读旧正文。
- **进缓存键**：提示词指纹必须进 `definitionSignature`（`PayrollAgentFactory.java:433`），
  否则快照更新后已缓存的智能体实例仍持有旧提示词。
- 解析优先级：`TUNABLE` 且开关开 → **本实例命中 rollout** → 覆盖版本；否则 classpath 基线。`LOCKED` 提示词**永不查库**。

**灰度口径（D8，已定）**：灰度是**实例/环境维度**，不是用户维度。`payroll.prompt.override.rollout` 取
`off`（默认，本实例不覆盖）/ `all`（本实例全量覆盖）/ `percent:<0-100>`（按 `hash(实例标识, key)` 稳定判定本实例是否覆盖）。
灰度通过部署实现：canary 实例设 `all`、存量实例设 `off`；按比例时各实例按哈希稳定命中。
rollout 在**快照刷新时判定一次**，同一实例内所有用户看到同一版本——这与「覆盖在智能体构建期生效」一致，也避免每轮解析。
按用户灰度需按请求解析提示词并重构「按定义缓存智能体」，列为独立立项（§2.2）。

**写入期守卫（D2 的落实）**：覆盖正文必须包含基线中的「安全锚点段落」（如写操作确认、引用溯源段），
缺失则拒绝保存并提示缺失段落标题。这是「整篇替换」方案能成立的前提——否则一次覆盖就能删掉安全规则。

**为什么不把提示词搬进数据库当期**：classpath 文件是发布的基线，保证「代码回滚 = 提示词回滚」这一最硬的回滚路径；
数据库只存差异。基线哈希随包发布，用于检测「代码侧改了基线但库里覆盖还在」的漂移（漂移只告警，不阻断）。

### 4.3 G3：可见性语义收敛与属主写保护

**事实纠正**：`visibility` 在对话侧无任何强制点（§3.3）。所以本规格做两件事，不做第三件：

1. **文档层**：把 `visibility` 明确定义为「管理台可见范围」，并从所有宣称「私有智能体对话隔离」的表述中删掉该承诺。
2. **代码层**：给 `PRIVATE` 智能体的**写操作**加属主保护——改（`PUT /api/agents/{id}`）、删、激活（`PUT /api/agents/{id}/active`）
   三者要求「请求人 == `createdBy`」或持 `ADMIN` 角色。`PUBLIC` 智能体不受影响。
3. **不做**：会话级隔离（见 §2.2 与 D4）。

**灰度**：`payroll.agent.owner-guard=off|observe|enforce`，默认 `off`。
`observe` 只记指标与日志（`payroll.agent.access.denied`，带 `mode` 维度），不拦；观察一周无异常再切 `enforce`。
这是本项目已验证过的灰度过场方式（`application-common.yml:290` 的 `payroll.team.active-user-ids` 同思路）。

**为什么放 `enforce` 而不直接硬上**：`createdBy` 历史上存在导入智能体（系统写入）与早期未填属主的数据，
硬上会把一批本应可编辑的智能体锁死。`observe` 阶段恰好用来盘点这类数据。

### 4.4 G4：技能发布双人复核

**数据模型**（V27）：`skill_publish_request`，记录「哪一次的 `skill_version` 想成为 `current`」。
关键设计：**版本行照旧追加**（正文先进库，可预览、可 diff），**但指针不前移**，直到审批通过。

- 单条待审约束用「`state=PENDING` 时 `pending_flag=1`，否则为 NULL」+ 唯一键 `(skill_id, pending_flag)` 实现。
  这是 MySQL 与 H2 都支持的「唯一索引允许多个 NULL」技巧——不用部分索引，因为两边语法不一致。
  **该项必须在双库各验证一次**（见 §7.3）。
- 审批动作在事务内：置 `APPROVED` → 前移 `skill_definition.current_version_id` → **`revision = revision + 1`** → 写审计 → 释放 `pending_flag`。
- **bump revision 不是可选项**：运行期靠 `skill_id:revision` 聚合指纹轮询感知变化（`JdbcSkillStore.java:815`，
  间隔 `application-common.yml:157-159`）。只前移 `current_version_id` 而不动 `revision`，运行期会继续服务旧版本直到重启——
  「审批通过但线上不变」是这里最典型的坑（§7.2 有无重启生效验收）。

**运行期接缝**：只改 `JdbcSkillStore` 的保存路径，新增一个「暂存」分支：
`approval=on` 时走「插版本 + 插请求，不前移指针」；`off` 时保持 `JdbcSkillStore.java:243-257` 原路径。

- **端口必须用 `default` 方法**：`SkillStore` 有**两个**实现——`JdbcSkillStore` 与 `NacosSkillRegistry`
  （`NacosSkillRegistry.java:26`）。Nacos 源没有审批语义，所以新方法在 `SkillStore` 里声明为
  `default` 抛 UnsupportedOperationException，只由 `JdbcSkillStore` 覆写。
  这与既有 `rollback` 的写法一致（`SkillStore.java:203-211` 就是 `default`）。若声明成抽象方法，
  `NacosSkillRegistry` 会被迫实现一个无意义的方法。
- 运行期读路径（`DbSkillRepository`）完全不变——它只认 `current_version_id`，指针不动就看不到新版本。

**权限（D5）**：提交沿用 `skill:manage`；审批新增 `skill:approve`，默认只有 `ADMIN` 持有。
规则「提交人 ≠ 审批人」在服务端强制，前端只做提示。

**兼容**：`approval=off`（默认）时接口全部退化为「提交即生效」的旧语义，前端隐藏审批页签。

### 4.5 G5：链路上报与效果闸门

**上报（D7）**：采用 **`-javaagent` 挂载 OTel Java Agent**，不改 `pom.xml`。

- 理由：本项目大量使用 `mvn -o` 离线构建，引入 `opentelemetry-sdk` + OTLP exporter 需要先补全本地仓库；
  javaagent 方案零依赖变更、零代码变更，且 `GlobalOpenTelemetry.getTracer(...)`（`GenAiTelemetry.java:48`）会自动接上 agent 提供的全局实例。
- 配置项走标准 OTEL 环境变量，不进本项目 `application-common.yml`——它们是进程级、由部署平台管理的。
- **部署清单（必须逐条落实）**：
  1. 仅生产/预发 profile 挂载；**本地开发不挂**（否则启动 +1–2s，叠加本项目「Debug 会挂起」的既有脆弱点）。
  2. 关闭噪声 instrumentation，只保留自定义 `gen_ai.*` span（`OTEL_INSTRUMENTATION_*_ENABLED=false` 按需关闭 JDBC/HTTP 库）。
  3. 采样 `OTEL_TRACES_SAMPLER=parentbased_traceidratio` + `OTEL_TRACES_SAMPLER_ARG=0.01`（预发 1.0）。
  4. 队列 `OTEL_BSP_MAX_QUEUE_SIZE=2048`，避免突发丢 span；导出失败不阻断业务。
- 预算：镜像 +~20MB、启动 +≤2s、RSS +≤64MB（见 §9.9）；风险见 §8（instrument 冲突、采样丢 span）。

**效果评测（记录 + 发布前阈值判读）**：新增 `@Tag("eval")` 的 `AgentEvalTest`，读取
`payroll-tests/src/test/resources/eval/` 下的黄金用例，按现有 `payroll-tests/src/test/java/io/agentscope/examples/payroll/agent/SemanticThresholdEvalTest.java:83-97` 的模式做**阈值断言**
（precision/recall/误判率），结果写 `agent_eval_run`（V28）。**它是「记录 + 人工判读」，不是自动阻断**：
发布前人工跑一次，阈值不达标则不发版（写入发布 checklist）。**不提供在线触发接口**（见 D7 说明）：

- 保存/上线动作（`AgentPublishGate`）保持纯本地确定性校验，绝不发模型请求；
- eval 只在 `mvn -o -pl payroll-tests test -Dgroups=eval` 时跑，结果落库供 `GET /api/admin/agents/{id}/eval-runs` 只读展示
  （列表不返回 `report_json`，详情走 `/{runId}`）；
- `report_json` 记录 `agent_version_no`、提示词生效版本号，以及**与上一次同类运行的关键指标差值**（baseline delta），
  使「这次比上次好还是坏」可比；列表接口不返回 `report_json`，详情按 `run_id` 单取（§9.9）。

### 4.6 数据模型汇总（V26 / V27 / V28）

三个文件都放在 `payroll-common/src/main/resources/db/migration/common/`，与 V25 同目录同风格。

**V26__prompt_override.sql**

```sql
-- 提示词运行期覆盖（G2）：classpath 仍是基线与默认值。
-- 档位不落库：可调白名单以配置 payroll.prompt.override.tunable-keys 为唯一来源，避免库与配置两处漂移。
-- 灰度（rollout）也不落库：按实例配置在快照刷新时判定一次，实例内所有用户同版本（D8）。
-- 与 V22 skill_definition/skill_version 同构：正文按版本追加，回滚只前移指针。
CREATE TABLE IF NOT EXISTS prompt_definition (
    prompt_key VARCHAR(64) PRIMARY KEY,
    baseline_path VARCHAR(200) NOT NULL,
    baseline_hash CHAR(64) NOT NULL DEFAULT '',
    current_version_id BIGINT,
    revision BIGINT NOT NULL,
    created_by VARCHAR(128),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_by VARCHAR(128),
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE IF NOT EXISTS prompt_version (
    version_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    prompt_key VARCHAR(64) NOT NULL,
    version_no INT NOT NULL,
    body_md LONGTEXT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    content_length INT NOT NULL DEFAULT 0,
    change_note VARCHAR(200) NOT NULL DEFAULT '',
    created_by VARCHAR(128),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_prompt_version_no (prompt_key, version_no),
    KEY idx_prompt_version_hash (content_hash)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
```

**V27__skill_publish_request.sql**

```sql
-- 技能发布复核（G4）。pending_flag 仅在 state=PENDING 时为 1，其余为 NULL；
-- 唯一键 (skill_id, pending_flag) 借「唯一索引允许多个 NULL」实现「同一技能同时只有一条待审」，
-- 避开 MySQL 与 H2 语法不一致的部分索引。
-- target_description / target_execution_enabled 承载暂存的元信息：仅改描述或执行开关、正文不变时
-- 不追加重复版本行，复核通过后由这两个字段回写定义行（审批事务内 bump revision 让运行期重载）。
CREATE TABLE IF NOT EXISTS skill_publish_request (
    request_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    skill_id VARCHAR(64) NOT NULL,
    target_version_id BIGINT NOT NULL,
    content_hash CHAR(64) NOT NULL,
    target_description VARCHAR(512) NOT NULL DEFAULT '',
    target_execution_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    state VARCHAR(16) NOT NULL DEFAULT 'PENDING',
    pending_flag TINYINT,
    change_note VARCHAR(200) NOT NULL DEFAULT '',
    submitted_by VARCHAR(128) NOT NULL,
    submitted_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    reviewed_by VARCHAR(128),
    reviewed_at TIMESTAMP,
    review_note VARCHAR(200) NOT NULL DEFAULT '',
    revision BIGINT NOT NULL,
    UNIQUE KEY uk_skill_publish_pending (skill_id, pending_flag),
    KEY idx_skill_publish_state (state, submitted_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
```

**V28__agent_eval_run.sql**

```sql
-- 效果闸门（G5）：eval 结果落库供回溯，不参与在线保存路径。
CREATE TABLE IF NOT EXISTS agent_eval_run (
    run_id BIGINT AUTO_INCREMENT PRIMARY KEY,
    agent_id VARCHAR(128) NOT NULL,
    agent_version_no INT NOT NULL DEFAULT 0,
    prompt_versions VARCHAR(512) NOT NULL DEFAULT '',
    suite VARCHAR(64) NOT NULL,
    case_count INT NOT NULL DEFAULT 0,
    pass_count INT NOT NULL DEFAULT 0,
    token_in BIGINT NOT NULL DEFAULT 0,
    token_out BIGINT NOT NULL DEFAULT 0,
    duration_ms BIGINT NOT NULL DEFAULT 0,
    status VARCHAR(16) NOT NULL DEFAULT 'RUNNING',
    report_json LONGTEXT,
    created_by VARCHAR(128),
    created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_agent_eval_run (agent_id, created_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
```

**迁移纪律（硬性）**：只新增文件，不改已发布的 V1–V25；建表带 `IF NOT EXISTS`；索引折进建表体，
不写独立 `CREATE INDEX`（MySQL 8 的 `CREATE INDEX` 不支持 `IF NOT EXISTS`，V1 头注已记）；需要回填时用
`INSERT ... SELECT ... WHERE NOT EXISTS`（与 `V25__agent_definition_versions.sql:18-21` 同构）。

### 4.7 接口汇总

| 能力 | 方法 | 路径 | 权限 | 审计事件 |
| --- | --- | --- | --- | --- |
| G1 读取可用 MCP 服务 | GET | `/api/agents/mcp-servers` | `agent:manage` | — |
| G1 新建（含 `mcpServers`） | POST | `/api/agents` | `agent:manage` | `agent.save`（既有） |
| G1 更新（含 `mcpServers`） | PUT | `/api/agents/{id}` | `agent:manage` | `agent.save`（既有） |
| G2 提示词列表 | GET | `/api/prompts` | `prompt:manage` | — |
| G2 版本时间线 | GET | `/api/prompts/{key}/versions` | `prompt:manage` | — |
| G2 保存覆盖 | PUT | `/api/prompts/{key}` | `prompt:manage` | `prompt.save` |
| G2 回滚 | POST | `/api/prompts/{key}/rollback` | `prompt:manage` | `prompt.rollback` |
| G2 清除覆盖 | DELETE | `/api/prompts/{key}` | `prompt:manage` | `prompt.clear` |
| G4 提交发布 | POST | `/api/skills/{id}/publish-requests` | `skill:manage` | `skill.publish.submit` |
| G4 待审列表 | GET | `/api/skills/publish-requests` | `skill:approve` | — |
| G4 通过 | POST | `/api/skills/publish-requests/{rid}/approve` | `skill:approve` | `skill.publish.approve` |
| G4 驳回 | POST | `/api/skills/publish-requests/{rid}/reject` | `skill:approve` | `skill.publish.reject` |
| G4 撤回 | DELETE | `/api/skills/publish-requests/{rid}` | `skill:manage`（仅本人） | `skill.publish.withdraw` |
| G5 运行历史 | GET | `/api/admin/agents/{id}/eval-runs` | `agent:manage` | — |
| G5 运行详情（含 `reportJson`） | GET | `/api/admin/agents/{id}/eval-runs/{runId}` | `agent:manage` | — |

统一契约（沿用既有实现）：
- 管理写接口带 `revision`，冲突返回 409（与 `AgentAdminController.java:350-362` 的回滚端点同款）；
- 新增管理接口一律四件套：`Permissions` 常量（**同时补 `labels()` 条目**，见 §4.9）→ `@RequirePermission` → 审计事件 → `*WebTest`；
- `AgentDefinition` 的 `mcpServers` 走「未声明保留已有」语义，与 `keepToolsWhenEmpty` 一致（`NacosAgentRegistry.java:311-313`）；
- `/api/agents/mcp-servers` 与既有 `GET /api/agents/{id}` 同一前缀：Spring 会优先匹配字面量路径，
  但为避免与合法智能体 id 撞名，智能体 id 仍受 `agent-` 前缀约束（`NacosAgentRegistry.java:322-325` 的生成规则），
  且该端点不做分页——它只返回环境里声明的服务名，量级是个位数。

### 4.8 前端

| 位置 | 改动 | 依赖 |
| --- | --- | --- |
| 智能体编辑抽屉 | 新增「MCP 服务」多选（数据来自 `/mcp-servers`）；未开启 scope 时置灰并提示当前为全局模式 | G1 接口 |
| 智能体卡片 | `PRIVATE` 增加「仅属主可改」角标；非属主打开编辑时只读 | G3 |
| 侧边栏新增「提示词」页 | 列表（键 / 当前版本 / 生效实例 / 更新时间）+ 版本时间线 + 纯文本编辑器 + 灰度比例（只读展示本实例 rollout 命中状态） | G2 接口 |
| 技能工作台新增「发布审批」页签 | 待审列表 + 正文与资源 diff + 通过/驳回（驳回必填原因） | G4 接口 |
| 智能体详情 | 「评测记录」只读列表（最近 10 次） | G5 |

前端验收方式沿用本项目惯例：无截图坐标点击，用脚本 `element.click()` 驱动（本机浏览器自动化约束）。
`approval=off` / `override.enabled=false` 时上述入口全部隐藏，不出现「点了报 404」的死按钮。

### 4.9 权限与配置键登记

**新增权限**：`PROMPT_MANAGE = "prompt:manage"`、`SKILL_APPROVE = "skill:approve"`。
**必须改两处，只改一处会导致权限永远无法授予**：

1. 常量块：`payroll-common/src/main/java/io/agentscope/examples/payroll/support/Permissions.java:12-41`
2. `labels()` 映射：`Permissions.java:84-121`

机制（已核实，不需要写迁移）：`known()` 用 `LABELS.containsKey` 过滤（`Permissions.java:124-126`），
`ALL = Set.copyOf(LABELS.keySet())`（`Permissions.java:47`），而内置角色每次启动都会被
`UPDATE roles SET permissions_json = ? WHERE code = ? AND builtin = TRUE` 覆盖
（`payroll-common/src/main/java/io/agentscope/examples/payroll/db/PayrollDatabase.java:646-661`，
注释即写明「新增权限码才能对旧库生效」）。**结论：加标签即等于给 ADMIN 授权，旧库也生效，无需 DDL。**

默认授权：`ADMIN` 两者都持有（由上机制自动成立）。`HR` 是否持有 `prompt:manage` **取决于 D3**：
若 D3 选 A（白名单只放面向运营语气的提示词），HR 可持有；若选 B 或白名单包含安全类提示词，则只给 ADMIN。
D3 未拍板前不写死 HR 的授权。

**新增配置键**：

| 键 | 取值 | 默认 | 生效方式 | 作用 |
| --- | --- | --- | --- | --- |
| `payroll.mcp.scope` | `global` \| `declared` | `global` | runtime 重启或轮询 | G1 过滤开关 |
| `payroll.prompt.override.enabled` | `true` \| `false` | `false` | 重启 | G2 总开关 |
| `payroll.prompt.override.rollout` | `off` \| `all` \| `percent:<0-100>` | `off` | 重启（本实例） | G2 实例级灰度（D8）：按 `hash(实例标识, key)` 稳定落桶，`percent` 决定本实例是否加载覆盖快照 |
| `payroll.prompt.override.tunable-keys` | 逗号分隔的提示词键 | 空（全部不可覆盖） | 重启 | G2 可调白名单，**唯一来源**（D3） |
| `payroll.agent.owner-guard` | `off` \| `observe` \| `enforce` | `off` | 重启 | G3 属主写保护 |
| `payroll.skill.publish.approval` | `off` \| `on` | `off` | 重启 | G4 复核开关 |

放置位置：`payroll-common/src/main/resources/application-common.yml`，与 `payroll.mcp.trust-read-only-hints`（`:276`）、
`payroll.team.active-user-ids`（`:290`）同块。

---

## 5. 决策点

> 一次拍板 3–4 个；未确认的决策，对应能力不进编码。拍板后回写到本文件正文。

### D1　G1 的写入期校验强度

- **A（推荐）**：backend 进程也注入 `PAYROLL_MCP_SERVERS`，保存时硬校验未知服务名。
- B：backend 不读环境，保存只告警，运行期静默忽略未知项。
- 影响：A 需改部署编排（给 backend 容器加同一变量），但能在保存时就拦住拼写错误；B 零部署改动，错配只能在运行期日志里发现。

### D2　G2 覆盖形态

- **A（推荐）**：整篇替换 + 安全锚点校验（缺锚点拒绝保存）。
- B：在基线后追加片段（基线永远生效，覆盖只加不改）。
- 影响：B 天然不会丢安全规则，但组合后的实际提示词需要「基线 + 片段」两段拼接才能读懂，回滚点不直观，且片段重复注入会随版本累积膨胀。A 更贴近 `skill_version` 的既有心智模型。

### D3　G2 的 TUNABLE 白名单

- **A（推荐）**：白名单 3–5 个面向运营语气的提示词（如 `active-agent-responsibility`）；安全、路由、工具契约类一律 `LOCKED`。
- B：全部可覆盖。
- 影响：B 等于把安全规则交给运行期修改，与「提示词与代码同版本发布」的既有约束直接冲突。

### D4　G3 的访问控制做到哪一层

- **A（推荐）**：管理台属主写保护 + 文档纠正语义（本规格范围）。
- B：会话级智能体绑定（`chat_session` 增 `agent_id`），实现真对话隔离。
- 影响：B 要改会话模型、路由、缓存键、前端选择器，且改变「全站一个核算智能体」的产品语义（`NacosRuntimeSettings.java:100-103`），属独立一轮。若组织确实需要「不同部门用不同智能体」，B 应单独立项。

### D5　G4 复核权限

- **A（推荐）**：新增 `skill:approve`，默认仅 `ADMIN`。
- B：复用 `skill:manage` + 服务端强制「提交人 ≠ 审批人」。
- 影响：B 不改角色数据，但同一权限池内互批，审计上无法区分「谁有权放行」。

### D6　G4 来源证明

- **A（推荐）**：不做密码学签名，用 `content_hash` + 审批人 + 审计。
- B：Sigstore/cosign 对技能包签名。
- 影响：B 需密钥管理 + 离线仓库新增依赖，与 `mvn -o` 冲突；收益只在开放外部市场时成立。

### D7　G5 上报装配方式

- **A（推荐）**：`-javaagent` 挂载 OTel Java Agent，零 pom 变更。
- B：pom 引入 `opentelemetry-sdk` + OTLP exporter，代码装配。
- 影响：B 引入新依赖，离线构建前须补全本地仓库，且要处理与现有 `opentelemetry-api` 的版本对齐；A 零代码，但镜像 +约 20MB，需验证 javaagent 与 Spring Boot 自动配置无冲突。

### D8　G2 的灰度口径

- **A（已定，2026-11-30）**：实例 / 环境级灰度。以 `payroll.prompt.override.rollout`（`off | all | percent:<0-100>`）
  对**部署实例**决定是否加载覆盖快照，`hash(实例标识, key)` 稳定落桶；同一实例内所有会话共享同一份提示词
  （与「全站一个核算智能体、按定义缓存实例」的现有结构一致，无需改缓存键）。
- B：按用户 ID 灰度。需按请求解析提示词，并把智能体缓存的键从「定义签名」扩到「定义签名 + 用户」，
  与全站共享实例的结构冲突，且会让缓存条目数按用户数线性膨胀。**列为独立立项，不在本规格实现**（见 §2.2）。
- 影响：A 不需要改缓存键、不需要冷却态，单个轮询周期内即生效，回滚只需把本实例 `rollout` 改回 `off`；
  代价是「灰度粒度到实例」而非「到人」，符合内部平台先小流量实例验证、再全量放开的运维习惯。

---

## 6. 分期、配置键登记与工作量

### 6.1 批次与依赖

| 批次 | 内容 | DDL | 前置 | 人日 |
| --- | --- | --- | --- | --- |
| A | G1（`mcpServers` + 过滤 + 写校验 + 前端多选）、G3（属主写保护 observe/enforce + 文档纠正） | 无 | 无 | 3.5 |
| B | G2（V26 + 覆盖快照 + 惰性访问器改造 + 提示词指纹进缓存签名 + 管理接口 + 提示词页） | V26 | A 的注入钩子模式 | 4.5 |
| C | G4（V27 + 暂存写 + 提交/复核接口 + 审批时 bump revision + 审批页签） | V27 | B 的 revision/审计模式 | 4 |
| D | G5（javaagent 装配 + V28 + eval 用例 + 阈值判读 + 只读接口） | V28 | 无（弱依赖 B，用于报告记录提示词版本） | 2.5 |

合计约 14.5 人日（不含联调与验收）。**A 与 B/C/D 无强耦合**，A 可先独立上线。
B/C 比初版各多 0.5 人日，用于「变更传播」——B 要把 24 处 `static final` 常量改为惰性访问器并把提示词指纹拼进缓存签名，
C 要在审批通过的事务里 bump `revision`，否则会出现「审批成功但运行期不生效」。

### 6.1.1 实施进度（滚动更新）

| 批次 | 状态 | 关键落地点 | 验证 |
| --- | --- | --- | --- |
| A | 已落地（默认关闭） | `AgentDefinition.mcpServers` + `PayrollAgentFactory` 作用域过滤；`owner-guard` observe/enforce；前端多选与属主守卫 | `McpScopeFilterTest`、属主守卫 Web 用例、开关全关时全量基线一致 |
| B | 已落地（默认关闭） | `payroll-common` `prompt` 包：`PromptLibrary` 热快照 + 覆盖解析 + `PromptOverrideRefresher`（复用 `payroll.skill.invalidation.poll-ms`）+ 提示词指纹进缓存签名；`V26`；`PromptAdminController` + 提示词页（`prompt_enabled` 控入口） | `PromptOverrideResolveTest`、`PromptOverrideRefresherTest`、`JdbcPromptOverrideStoreTest`、`PromptAdminWebTest`；前端 vitest + build |
| C | 已落地（默认关闭） | `V27`；`JdbcSkillStore` 暂存写（追加版本行不动指针）+ `approvePublish`（同事务 APPROVED→前移指针→`revision+1`→审计→释放待审）+ 驳回/撤回；`SkillAdminController` 提交/复核/驳回/撤回接口与 `skill:approve` 权限；`workbench` 新增「待审」页签（`publishApproval` 开启才出现） | `JdbcSkillStorePublishTest`（7）、`SkillPublishRequestWebTest`（4）、`SkillPublishDegradedWebTest`（1）；前端 vitest + build |
| D | 已落地（记录型，不阻断发布） | `V28__agent_eval_run.sql`；`AgentEvalRunStore` + `JdbcAgentEvalRunStore`（列表不读 `report_json`、`latestBefore` 只取同 suite 上次）；`AgentAdminController` 增 `GET /{id}/eval-runs` 与 `/{id}/eval-runs/{runId}`；`AgentEvalTest`（`@Tag("eval")`，50 例确定性路由金标，写 `agent_eval_run` 并带 baseline delta）；部署侧 `docker/docker-compose.otel.yml` + `docs/deployment-matrix.md` §3.1（不改 pom、本地不挂） | `AgentEvalRunStoreTest`（2）、`AgentAdminWebTest#evalRunsAreReadOnlyWithDetailOnlyReport`（1）、`AgentEvalTest`（50/50，precision=1.000，recall=1.000，veto=0.000） |
| E | 已落地 | 全量 `mvn -o -DexcludedGroups=integration,e2e,eval test` + `package` + 文档回写；修正 V26–V28 与 G4 权限拆分引入的过期测试断言（`SchemaMigrationTest`/`DdlSyntaxTest`/`MigrationRecoveryTest`/`SkillAdminControllerTest`） | 全量单元套件 `1635/0/0/6` BUILD SUCCESS；`mvn -o -q -DskipTests package` 通过；定向 `integration`（`AgentAdminWebTest#evalRunsAreReadOnlyWithDetailOnlyReport`）与 `eval`（`AgentEvalTest` 50/50）通过；前端 `vite build` + `vitest` 45/45 |

### 6.2 每批次出口判据

- A：`payroll.mcp.scope=declared` 时，未声明 MCP 的智能体工具集不含任何 MCP 工具；`owner-guard=observe` 能在日志与指标里看到「非属主尝试改私有智能体」；开关全关时全量测试与基线一致。
- B：`override.enabled=true` + 本实例 `rollout=all`，发布覆盖版本后**不重启**，在 `payroll.skills.invalidation.poll-ms` 一个周期内当前提示词生效；对照实例（`rollout=off`）仍走基线；清除覆盖后正文与 classpath 逐字节一致；缺锚点的覆盖被拒。
- C：`approval=on` 时提交人无法自批；通过后 `revision` 在同一事务内 `+1`，运行期在轮询周期内拿到新指针（**无需重启**）；驳回后指针不动；`approval=off` 时接口退化为旧语义。
- D：配置 OTLP 端点后后端可见 `gen_ai.*` span；`mvn -o -pl payroll-tests test -Dgroups=eval` 产出一条 `agent_eval_run`，并做阈值判读（precision/recall/veto 不低于 `payroll-tests/src/test/java/io/agentscope/examples/payroll/agent/SemanticThresholdEvalTest.java:83-97` 的同名阈值）且与上一次运行的差值在容许范围内；在线保存路径零模型调用（用 mock 断言）。

### 6.3 配置键登记

本规格引入的键（全部在 §4.9 表内，此处汇总以便机械核对）：

`payroll.mcp.scope`、`payroll.prompt.override.enabled`、`payroll.prompt.override.rollout`、`payroll.prompt.override.tunable-keys`、
`payroll.agent.owner-guard`、`payroll.skill.publish.approval`。

**刻意不新增的键**：`agent_eval_run` 不做自动清理，也就不给「保留天数」配置键——
单次发布 50 行、年增量可忽略（§9.4），凭空加一个没人消费的键只会变成死配置。
真需要归档时用一次性 SQL，不预先造开关。

已存在、本规格复用不改语义的键：`payroll.mcp.trust-read-only-hints`、`payroll.team.active-user-ids`。

新增指标：`payroll.agent.mcp.filtered`（计数）、`payroll.agent.access.denied`（计数，`mode` 维度）、
`payroll.prompt.override.hits`（计数，`key` 维度）、`payroll.skill.publish.pending`（gauge）。

---

## 7. 验证方式

### 7.1 机械校验

```bash
# 规格自身：file:line 引用、Java 类型、配置键
bash .qoder/skills/spec-executability-audit/scripts/check-spec-claims.sh docs/skill-agent-governance-spec.md

# 离线构建与全量测试（CI 同款分组排除）
mvn -o -q -DskipTests package
mvn -o -DexcludedGroups=integration,e2e,eval test

# 架构边界（新增 prompt 包必须先进 PLATFORM_PACKAGES）
mvn -o -pl payroll-tests test -Dtest=ArchitectureRulesTest
```

### 7.2 逐项可证伪验收

| 项 | 验收动作 | 期望 |
| --- | --- | --- |
| G1 | 构造两个智能体，A 声明 `hr`、B 不声明，`scope=declared` 下打印两者 `toolkit.getToolNames()` | B 无 `hr` 工具；A 有 |
| G1 | 修改 A 的 `mcpServers` 后不重启，发一轮对话 | 缓存签名变化导致重建，工具集随声明变化 |
| G2 | 覆盖版本写坏（删掉「写操作确认」段） | 保存被拒，提示缺失锚点 |
| G2 | 实例 X `rollout=all`、实例 Y `rollout=off`，各发一轮 | X 用覆盖版，Y 用基线；两实例 `payroll.prompt.override.hits` 只在 X 增长 |
| G2 | 发布覆盖版本后**不重启**，等一个 `payroll.skills.invalidation.poll-ms` 周期再发一轮 | 轮询周期内当前提示词切到覆盖版（快照热替换），无需重启 |
| G3 | 非属主对 `PRIVATE` 智能体调改/删/激活 | `observe` 只记 `payroll.agent.access.denied`；`enforce` 返回 403 |
| G4 | 提交人尝试审批自己提交的请求 | 拒绝；换另一 `skill:approve` 用户通过后指针才动 |
| G4 | 他人通过审批后**不重启**，等一个轮询周期 | `skill_definition.revision` 已 `+1`，运行期在周期内加载新指针（目录指纹变化驱动失效） |
| G4 | `approval=off` 下走旧保存路径 | `current_version_id` 立即前移，行为与今天一致 |
| G5 | 不带 OTel agent 启动 | 无 span 上报，日志无异常（no-op 保持） |
| G5 | eval 用例跑完后查 `agent_eval_run` | 有 `case_count`/`pass_count`/提示词版本记录 |
| G5 | 连跑两次 eval，对比两次 `agent_eval_run` | 阈值判读：precision/recall/veto 不低于 `payroll-tests/src/test/java/io/agentscope/examples/payroll/agent/SemanticThresholdEvalTest.java:83-97` 同名阈值，且两次差值的绝对值在容许范围内（超过则标记回退） |

### 7.3 双库验证（硬性）

V26/V27/V28 必须在 H2（`MODE=MySQL`）与 MySQL 8 各执行一次，重点验证 `V27` 的
`UNIQUE KEY (skill_id, pending_flag)` 在两边都允许「多条 NULL、最多一条 1」。
执行方式复用现有 db 源启动流程（见 `docs/` 部署手册），不在本规格重复命令。

> 本轮状态：H2（`MODE=MySQL`）已随全量测试执行验证（28 个迁移全部应用，`SchemaMigrationTest`/`DdlSyntaxTest`/`MigrationRecoveryTest` 通过）；MySQL 8 执行尚未在本机执行（缺 `PAYROLL_TEST_MYSQL_*` 环境变量与 mysql 客户端，`sharedMigrationsApplyOnRealMysql` 以 `Assumption` 跳过），发布前仍须按本节补跑。

### 7.4 真机验收

Web（8080）与 runtime（8100）均以 **Run** 方式启动（禁用 Debug），离线构建；按 §4.8 逐页走查，
并确认全部开关保持默认（`scope=global`、`override.enabled=false`、`override.rollout=off`、`owner-guard=off`、`publish.approval=off`）时界面与今天完全一致。

### 7.5 影响清单（实施时必须逐项勾掉）

| 层 | 新增/改动 | 备注 |
| --- | --- | --- |
| 领域 | `AgentDefinition` 加 `mcpServers` + 兼容构造器 | 改完 grep 复验 6 个构造点（§4.1） |
| 领域 | 新包 `io.agentscope.examples.payroll.prompt..`（承载覆盖解析与存储端口） | 需加入 `ArchitectureRulesTest.java:66-76` 的 `PLATFORM_PACKAGES`，否则等于没有边界约束 |
| 端口 | `SkillStore` 新增 `default` 暂存方法 | `NacosSkillRegistry`（`NacosSkillRegistry.java:26`）不得被迫实现 |
| 存储 | `JdbcSkillStore` 覆写暂存方法 | 事务内「插版本 + 插请求」 |
| 存储 | 审批通过在**同一事务**内 `skill_definition.revision = revision + 1` | 让目录指纹（`JdbcSkillStore.java:815`）变化，驱动轮询失效；漏此步则「审批成功但运行期不生效」 |
| 存储 | 新增 `JdbcPromptOverrideStore`（新建） | 与 `JdbcSkillStore` 同风格，放 `payroll-common` |
| 应用 | `PayrollAgentFactory` MCP 过滤 + 缓存签名加 `mcpServers` | 签名在 `PayrollAgentFactory.java:433` |
| 应用 | `PromptLibrary` 可热替换快照（`installSnapshot`）+ 24 处 `static final` 改惰性访问器 + 提示词指纹进 `definitionSignature` | 快照由既有轮询刷新（`application-common.yml:157-159`）；不改缓存键维度，仅让指纹随快照变化 |
| Web | `AgentAdminController`（`mcpServers` 透传 + 属主守卫）、新增 **`PromptAdminController`**、`SkillAdminController` 增发布复核端点 | 控制器只放 `web` 包（R4，`ArchitectureRulesTest.java:148-159`） |
| Web | `Permissions` 常量 + `labels()` 两处 | 见 §4.9 |
| 前端 | 5 处（§4.8） | 开关关闭时隐藏入口 |
| 迁移 | `V26__prompt_override.sql`、`V27__skill_publish_request.sql`、`V28__agent_eval_run.sql` | 只增不改，双库验证 |
| 测试 | **`McpScopeFilterTest`**（新建）、**`PromptOverrideResolveTest`**（新建）、**`PromptAdminWebTest`**（新建）、**`SkillPublishRequestWebTest`**（新建）、**`AgentEvalTest`**（新建，`@Tag("eval")`）、`AgentAdminWebTest` 与 `SkillAdminControllerTest` 增用例、`ArchitectureRulesTest` 更新包清单 | 与「四件套」一一对应 |
| 部署 | 新增 `docker/docker-compose.otel.yml` 可选覆盖层（挂载宿主机 agent jar + OTEL_* 环境）；默认不叠加、不下载 | 清单见 `docs/deployment-matrix.md` §3.1 |
| 文档 | 本文件 + `active-agent-responsibility.md` / 部署手册中的 `visibility` 语义纠正 | 只改语义表述，不动未提交的 KB/rerank 文件 |

---

## 8. 风险

| 风险 | 触发条件 | 影响 | 缓解 |
| --- | --- | --- | --- |
| `AgentDefinition` 加组件破坏序列化 | 旧的 `payload_json` 无 `mcpServers` 字段 | 反序列化为 null → 归一为空列表 | 兼容构造器 + `tools` 同款空值归一（`AgentDefinition.java:38`） |
| 49 处 `new AgentDefinition(` 编译失败 | 只加组件不加兼容构造器 | 全模块编译中断 | 必须新增 14 参转发构造器，先编译后改逻辑 |
| 提示词覆盖发布后不生效 | 快照未刷新 / 轮询未跑 | 灰度切换失效 | 快照随既有 `payroll.skills.invalidation.poll-ms`（`application-common.yml:157-159`）刷新；监控 `payroll.prompt.override.hits`，一个周期内无增长即告警 |
| 24 处 `static final` 漏改 | 只改了部分常量 | 被漏的提示词恒为 classpath 旧值，覆盖写了也不生效 | 逐个 key 断言「快照变化后值随之变化」，测试覆盖全部可覆盖键；改完 grep 复验 `static final .*PromptLibrary.get` 应为 0 |
| 审批通过未 bump revision | 只在请求表置为生效，未动 `skill_definition.revision` | 审批成功但目录指纹不变，运行期永远拿旧指针 | 审批通过在同一事务内 `revision = revision + 1`（§4.4/§7.5），双库验证 |
| 覆盖版本删掉安全规则 | 运营整篇覆盖 | 安全规则失效 | D2 安全锚点校验 + `LOCKED` 档位 |
| `pending_flag` 唯一键在 H2/MySQL 行为不一致 | 部分索引语义差异 | 单待审约束失效 | 双库各跑一次；不达标则退回应用层 `SELECT ... FOR UPDATE` |
| javaagent 与 Boot 冲突 / 拖慢本地 | 重复 instrumentation；本地误挂 | 启动异常、链路缺失、本地变慢 | 仅生产/预发 profile 挂载，本地不挂；关闭噪声 instrumentation；失败即移除 agent 回到 no-op |
| `createdBy` 历史数据为空 | 早期导入智能体 | `enforce` 下无人可改 | `observe` 期盘点，空属主按「仅 ADMIN 可改」处理 |
| eval 拉高 CI 时间 | 误把 eval 纳入 PR 门禁 | PR 变慢 | 保持 `excludedGroups=eval`（`ci.yml:22`），eval 只在发布前跑 |

---

## 9. 技术可实施性强化（架构视角）

### 9.1 变更分级

| 级别 | 定义 | 本规格中的项 | 审批 | 回滚 |
| --- | --- | --- | --- | --- |
| **L1 代码发布** | 改 jar，需重启 | G1 过滤逻辑、G2 解析器与接口、G3 守卫、G4 暂存写、G5 eval 用例 | 代码评审 + 全量测试 | 回滚镜像（5–10 分钟） |
| **L2 配置开关** | 改配置，重启或热生效 | `payroll.mcp.scope`、`payroll.prompt.override.enabled`、`payroll.prompt.override.rollout`、`payroll.agent.owner-guard`、`payroll.skill.publish.approval`、OTel 采样率 | 值班 | 改回开关（秒级–1 分钟） |
| **L3 数据变更** | DDL / 存量数据 | V26、V27、V28 | DBA 复核 + 双库验证 | 只增不改，无需回滚（表可留空，能力不启用即无影响） |

**核心纪律：L1 与 L2 必须分离。** 代码上线时所有新开关保持旧行为（`scope=global`、`override.enabled=false`、
`override.rollout=off`、`owner-guard=off`、`publish.approval=off`）。「上线」与「生效」是两次独立变更，出问题只回滚 L2，不碰代码。

### 9.2 三板斧对照

| 项 | 可灰度 | 可监控 | 可回滚 |
| --- | --- | --- | --- |
| G1 | `scope` 按实例灰度；先单实例 `declared` 观察工具集差异 | `payroll.agent.mcp.filtered` 计数；启动日志打印每智能体可见 MCP 服务 | 开关回 `global`（无需重启若走轮询） |
| G2 | 实例/环境级灰度（D8）：`rollout` 逐实例 `off→percent→all`；先 1 个键、1 个实例 | `payroll.prompt.override.hits{key}`；漂移告警（基线哈希 ≠ 记录哈希） | 本实例 `rollout=off`，或删覆盖/回滚指针，轮询周期内生效 |
| G3 | `off → observe → enforce` 三段 | `payroll.agent.access.denied{mode}` | 直接回 `off` |
| G4 | `off → on`，先只对单个技能开 | `payroll.skill.publish.pending` gauge；审计事件可查 | 回 `off`，已生效版本可用既有回滚接口（`JdbcSkillStore.java:1040`） |
| G5 | 采样率 1% → 10% → 100%；eval 仅发布前跑 | OTel 后端 span 数、`agent_eval_run` 通过率 | 移除 javaagent 即回 no-op |

### 9.3 发布批次与依赖（含并行度）

```
批次 A（无 DDL，3.5 人日） ── 可独立上线、可独立回滚
   ├─ G1 ─┐
   └─ G3 ─┘
批次 B（V26，4.5 人日） ── 复用 A 的「静态注入钩子」模式，但代码不依赖 A；含 24 处惰性访问器改造
批次 C（V27，4 人日） ── 复用 B 的 revision/审计模式；审批通过事务内 bump revision
批次 D（V28，2.5 人日） ── 与 B 弱依赖（报告记录提示词版本）；可与 A 并行
```

A 与 B/C/D 可并行开发、串行发布。串行发布是为了「一次只让一个开关生效」，便于归因。

### 9.4 容量与成本估算（按 20 智能体 / 1000 轮/日 估算）

| 资源 | 增量 | 说明 |
| --- | --- | --- |
| `agent_version` 增长 | ~100 行/日、~400KB/日 | 已有表（V25），本规格只加字段；建议保留每智能体最近 50 版 |
| `prompt_version` | 每键每次编辑 1 行，正文通常 <8KB | 可忽略；保留最近 20 版 |
| `skill_publish_request` | ~10 行/日 | 可忽略；终态记录保留 180 天 |
| `agent_eval_run` | 每次发布 50 行（50 用例） | 可忽略；`report_json` 上限建议 256KB |
| span 量 | ~5 span/轮 × 1000 = 5000/日 | 生产 1% 采样 ≈ 50 span/日；预发 100% |
| eval token | 50 用例 × ~4.5K ≈ 225K tokens/次 | 仅发布前跑，单次成本可忽略 |

### 9.5 幂等迁移纪律

- 只新增 `V26`/`V27`/`V28`，不改已发布脚本；
- 建表带 `IF NOT EXISTS`，索引折进建表体（MySQL 8 `CREATE INDEX` 无 `IF NOT EXISTS`）；
- **不做 `ALTER`**：三个能力都靠新表承载，不改既有表 → 零锁表、无需 gh-ost/pt-osc；
- 回填用 `INSERT ... SELECT ... WHERE NOT EXISTS`（`V25__agent_definition_versions.sql:18-21` 同构）；
- 双库各跑一次（§7.3）。

### 9.6 逐项止血预案

| 项 | 现象 | 判据 | 止血动作 | 根因入口 |
| --- | --- | --- | --- | --- |
| G1 | 智能体工具缺失/报错 | 启动日志「可见 MCP 服务」与预期不符 | `payroll.mcp.scope=global` 重启 | `PayrollAgentFactory` MCP 注册日志 |
| G2 | 回答风格突变/丢安全规则 | `payroll.prompt.override.hits` 异常增长；用户反馈 | `payroll.prompt.override.enabled=false` 重启 | 提示词页版本时间线 + 审计 `prompt.save` |
| G3 | 管理员无法编辑某智能体 | `payroll.agent.access.denied{mode=enforce}` 上升 | `owner-guard=observe` | 审计 + `createdBy` 盘点 |
| G4 | 技能无法发布/无法生效 | `payroll.skill.publish.pending` 只增不降 | `publish.approval=off` | 审批页签 + `skill.publish.*` 审计 |
| G5 | 链路缺失/启动失败 | OTLP 后端无 span；启动异常 | 移除 javaagent | 启动日志 + agent 自带诊断 |

### 9.7 DoD（完成定义）

- [ ] `check-spec-claims.sh` 退出码 0（新建候选人工确认后）
- [ ] `mvn -o -DskipTests package` 通过
- [ ] `mvn -o -DexcludedGroups=integration,e2e,eval test` 0 失败
- [ ] `ArchitectureRulesTest` 通过（新增 `prompt` 包已进 `PLATFORM_PACKAGES`，`ArchitectureRulesTest.java:66-76`）
- [ ] V26/V27/V28 在 H2 与 MySQL 8 各执行一次
- [ ] §7.2 全部验收有证据（日志/指标/断言）
- [ ] 各开关保持默认（`scope=global`、`override.enabled=false`、`override.rollout=off`、`owner-guard=off`、`publish.approval=off`）时，全量测试与基线一致（证明「上线不等于生效」）
- [ ] 24 处 `static final PromptLibrary.get` 全部改为惰性访问器，grep 复验计数为 0
- [ ] G2：发布覆盖后不重启，一个轮询周期内生效（实例 `rollout=all` 生效、对照实例 `rollout=off` 不生效）
- [ ] G4：审批通过后 `revision` 已 `+1`，不重启一个轮询周期内运行期加载新指针
- [ ] G5：eval 做阈值判读并与上次运行差值比对，`payroll-tests/src/test/java/io/agentscope/examples/payroll/agent/SemanticThresholdEvalTest.java:83-97` 同名阈值不退化
- [ ] 前端五处改动经真机走查，无死按钮
- [ ] 新增管理接口四件套齐全
- [ ] javaagent 仅在部署 profile 挂载，本地开发不挂

### 9.8 不做清单的投入产出判断

见 §2.2。核心判断：**MCP-native 化与多租户是「换架构」，本规格是「补治理」**。
在「单租户内部企业平台」这一定位下，治理补齐的边际收益远高于架构重写，且前者可在两周内分批交付、每批可独立回滚。
把这两件事混在一轮做，会让不可回滚的架构改动与可回滚的治理改动绑在同一个发布里——这恰恰是要避免的。

### 9.9 性能与容量预算

设计目标是**不把任何 I/O 放到对话热路径**，并复用既有轮询而非新增定时器。逐项预算如下。

| 维度 | 改动前 | 改动后 | 预算结论 |
| --- | --- | --- | --- |
| 提示词读取 | 类加载时一次性写入 ConcurrentHashMap（`PromptLibrary.java:22`） | 每次经惰性访问器读当前快照，等价一次 map 查表 | 纳秒级，逐 token 不触发；提示词仍在会话构建期解析一次，不进流式循环 |
| 快照刷新 | 无 | 复用 `payroll.skills.invalidation.poll-ms`（默认 15000，`application-common.yml:157-159`）周期 | 不新增定时器；每周期一次目录指纹查询（既有开销） |
| 智能体重建 | 定义签名变化时重建（`PayrollAgentFactory.java:433`） | 签名新增提示词指纹；仅当快照内容变化才变 | 常态下重建次数 ≈0；每次发布最多触发一轮重建 |
| 内存 | 无快照 | 不可变快照 map，20 键 × <8KB ≈ <200KB | 远小于会话缓存（受既有上限约束），可忽略 |
| 指标基数 | — | `hits{mode?}`、`mcp.filtered`、`access.denied{mode}`、`publish.pending` | 维度均小基数（key 仅在白名单 3–5 个、mode 三态），无标签膨胀 |
| span / javaagent | 无上报 | 生产 `parentbased_traceidratio=0.01`、BSP 队列 2048 | 1% 采样下 CPU 开销可忽略；队列满即丢弃，不阻塞业务线程 |
| 端到端 | 基线 P95 | 不变 | 上述均不在逐 token 循环内；发布后按 §7.4 真机对照 P95 不回归即通过 |

一句话：**性能风险不是吞吐，而是「改完不生效」**——所以本规格把「变更传播链路」（轮询 + 指纹 + 事务内 bump revision）
当作一等公民设计，而不是事后补丁。
