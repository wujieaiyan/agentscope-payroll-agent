# 知识库路由规则外置规格（kb-rules）

- 状态：**v0.2 评审回写，未实施**；实施后 L0 行为与现状逐条一致（150 条 eval + 现有单测 0 差异）
- 日期：2026-12-03
- 关联：`docs/kb-routing-policy-spec.md`（L0/L1/L2 分层与优先级）、`docs/semantic-routing-remediation-spec.md`
- 硬约束：薪酬链路不变；L0 只决定"是否检索"，不改执行者；词表内容逐条搬移，不在本次改词义

## 一、结论

采用业界通行的 **behavior in code, data in config**：

- **数据外置**：词表、版本、单规则开关进入 `routing/kb-rules.json`（classpath 基线 + 可选外部覆盖，mtime 热更新）；
- **行为留码**：判定优先级（薪酬 > 显式 > 追问 > 关键词 > 绑定）、抑制关系（actionGuard 抑制追问）、匹配语义（ASCII 词边界 / CJK 子串）仍在代码中，用表驱动测试锁死；
- **不引入规则引擎/DSL**：当前 6 类规则、约 100 个词，Drools/OPA/CEL 属过度设计。

与仓库已有范式对齐：`FallbackRoutingRules`（`payroll-agent/.../router/FallbackRoutingRules.java:21-25`）已实现"classpath 基线 + 外部覆盖 + mtime 热更新 + 解析失败保留上一版"，本方案复用同一模式。

## 二、目标与非目标

### 目标

1. **单一来源**：`KbChatIntent`、`KbRoutingPolicy`、`TeamIntentExtractor` 三处词表收敛为一份数据；
2. **可运维**：改词不发版；文件版本号可追溯；解析失败不影响线上；
3. **可灰度**：总开关之外，薪酬否决 / 创作豁免 / 关键词强制可独立开关；P2 支持新旧规则影子对比；
4. **可观测**：每次决策可回显 `rules_version`；命中可按版本聚合。

### 非目标

1. 不引入规则引擎、DSL、管理台编辑器；
2. 不改变 L0/L1/L2 优先级与合并规则（`KbRoutePlanner` 不动）；
3. 不做多租户、按语言分区（后续独立规格）；本次仅修复英文词边界这一实现缺陷；
4. 不改语义层种子、阈值与开关；
5. 不在本次顺带修复"再见→追问"等单字误命中（见 §12 D6，单独变更）。

## 三、现状证据

| 问题 | 证据 |
| --- | --- |
| 词表硬编码 | `payroll-common/.../agent/KbChatIntent.java:14-32`、`KbRoutingPolicy.java:15-37` |
| 三处漂移 | `payroll-agent/.../team/TeamIntentExtractor.java:39-42` 的 `KB_KEYWORDS` 与 `KbChatIntent.KB_MARKERS` 不同源 |
| 配置只有粗开关 | `application-common.yml:225-230` 仅 `enabled/follow-up/bound-candidate/action-guard/max-chars` |
| 无版本可追溯 | `KbRoutingPolicy.Result` 无 `rulesVersion`；`ChatRouting.Kb` 只记 `source` |
| 匹配语义不一致 | L0 用裸 `contains`；`FallbackRoutingRules.Trigger`（:196-213）已对 ASCII 做词边界 |
| 规则与评测不同源 | `payroll-tests/.../router/KbRoutingEvalTest.java` 读 `routing/kb-routing-cases.json`，不校验词表版本 |

## 四、数据模型

新增 `payroll-common/src/main/resources/routing/kb-rules.json`（唯一默认值，Java 不再保留第二份）：

```json
{
  "version": "2026-12-03.1",
  "payroll": ["工资", "薪资", "..."],
  "kb": ["知识库", "制度", "..."],
  "creative": ["诗", "歌词", "..."],
  "creative_explicit": ["知识库", "制度", "..."],
  "explicit": ["按知识库", "根据资料", "..."],
  "follow_up": ["再", "继续", "..."],
  "strong_other": ["视频", "写作", "..."]
}
```

- 键与现有常量一一对应：`PAYROLL_MARKERS / KB_MARKERS / CREATIVE_MARKERS / KB_EXPLICIT_MARKERS / EXPLICIT_MARKERS / FOLLOW_UP_MARKERS / STRONG_OTHER_MARKERS`；
- `version` 必填，格式 `yyyy-MM-dd.N`；每次改词必须递增；
- 词条：去首尾空白、非空、同组内去重；跨组允许重复（如"导出"同属行动词与强他域词）；
- **未知字段 fail-fast**（Jackson 严格模式），防止拼写错误静默生效；
- 匹配语义在代码：文本先 `NFKC + trim + lowercase`；纯 ASCII 词条按 `(?<![a-z0-9])词(?![a-z0-9])` 匹配，其余按子串匹配（与 `FallbackRoutingRules.Trigger` 一致，提取为 `payroll-common` 的共享 `MarkerMatcher`）。

## 五、加载与热更新

新增 `payroll-common/.../agent/KbRoutingRules.java`（纯 Java，无 Spring）：

```java
public final class KbRoutingRules {
    public static void configure(String externalFile); // 启动装配，空串=仅基线
    public static Snapshot current();                  // 每轮调用：最多一次 stat
    public record Snapshot(String version, List<Marker> payroll, ...) {}
    static void resetForTest();
}
```

| 场景 | 行为 |
| --- | --- |
| classpath 基线缺失或非法 | **启动失败**（`IllegalStateException`）——无规则等于静默失去否决，宁可不可用 |
| 外部文件非法/不可读 | WARN，保留上一版；启动时退回基线 |
| 外部文件变更 | 按 `lastModified + size` 检测（规避 Windows/网络盘 mtime 粒度），原子替换；解析失败保留上一版 |
| 并发 | `volatile` 不可变快照；热更新在锁内重建，读路径无锁 |
| 每轮开销 | 一次 `Files.getLastModifiedTime` + 必要时 `size`，无解析 |

配置键：`payroll.chat.kb-rules.file`（环境变量 `PAYROLL_KB_RULES_FILE`，默认空）。

## 六、开关与兼容

- 保留 `payroll.chat.kb-policy.enabled` 作为**主开关**：`false` 时退化为 `KbChatIntent` 的纯关键词行为（与今天一致）；
- 新增三个独立子开关（默认 `true`，仅在 `enabled=true` 时生效）：
  - `payroll.chat.kb-policy.payroll-veto`（薪酬否决）
  - `payroll.chat.kb-policy.creative-guard`（创作豁免）
  - `payroll.chat.kb-policy.keyword-force`（关键词强制）
- `KbRoutingPolicy.Options` 增加字段，**保留现有 5 参构造器**（4 处测试在用：`KbRoutingPolicyTest:14/17`、`AgentEvalTest:45`、`KbRoutingEvalTest:33`），新增 8 参规范构造器；
- `Result` 增加 `rulesVersion`（record 主构造器变更，仓库内调用点仅 `KbRoutingPolicy` 自身与测试，一次性改完）。

## 七、可观测

| 通道 | P1 | P2 |
| --- | --- | --- |
| 日志 | `[知识库][路由] rules=2026-12-03.1 policy=... source=...` | 热更新日志限频 |
| 预览接口 | `l0.rules_version` 字段 | — |
| 影子事件 | `env.l0_rules_version`（JSONL 加字段，旧文件不受影响） | — |
| `routing_json` | 不做（5 处构造点，兼容成本高） | `ChatRouting.Kb` 增可空 `rulesVersion`，旧快照为 null |
| 指标 | 不做 | `payroll.router.l0.hits{decision,source,version}` 计数，对齐 `METRIC_FALLBACK` |

## 八、测试与门禁

| 用例 | 断言 |
| --- | --- |
| `KbRoutingRulesTest` | 基线可解析；版本非空；空词/重复词/未知字段失败；ASCII 词边界（`which` 不命中 `hi`）；NFKC 全角归一 |
| `KbRoutingRulesReloadTest` | 临时文件改写后热更新；损坏文件保留上一版并 WARN；缺失文件回退基线 |
| `KbRoutingPolicyEquivalenceTest` | 150 条 `kb-routing-cases.json` 的 `policy/need_kb` 与期望 0 差异（复用 `KbRoutingEvalTest` 的夹具） |
| `TeamIntentConsistencyTest` | 团队 KB 任务判定与 `KbChatIntent` 使用同一份词表（抽样 20 词双向一致） |
| 回归 | `mvn -o test` 全量；`-Dpayroll.eval.routing=true` 跑 eval |

发布门禁：`kb-rules.json` 的 `version` 变化时，PR 必须附上 eval 结果；CI 默认不跑 eval（`@Tag("eval")`），由发布人执行并贴输出。

## 九、发布与回滚

1. **默认随制品发布**：`kb-rules.json` 打进 jar，多实例天然一致；
2. 外部覆盖文件**只允许单实例排障**，不得作为集群常规配置（否则各节点版本漂移，见 §11）；
3. 回滚 = 将 `version` 回退并重新发布，或 git revert 对应提交；
4. 禁止无版本号修改；`version` 与日志/影子事件绑定，可定位"某轮用了哪版词表"。

## 十、实施顺序与工期

| 步骤 | 内容 | 预估 |
| --- | --- | --- |
| 1 | 提取 `MarkerMatcher` 到 `payroll-common`；`FallbackRoutingRules` 改为委托（行为不变） | 0.25d |
| 2 | 新增 `kb-rules.json`（逐条搬移现有词表）与严格 schema 校验 | 0.25d |
| 3 | 实现 `KbRoutingRules` 加载/热更新/快照 | 0.5d |
| 4 | 改接 `KbChatIntent`、`KbRoutingPolicy`、`TeamIntentExtractor`；`Options` 兼容构造器 | 0.5d |
| 5 | 测试（§8）与 eval 对拍 | 0.5d |
| 6 | 文档回写（`kb-routing-policy-spec` 现状表、handoff） | 0.25d |

合计约 **2 人日**，无新增依赖，不需数据库变更。

## 十一、风险

| 风险 | 等级 | 缓解 |
| --- | --- | --- |
| 多实例各读本地覆盖文件导致版本漂移 | 高 | 覆盖文件仅限单实例排障；集群走随包发布；P3 接 Nacos 版本化配置 |
| 规则文件绕过代码评审被热改 | 高 | 强制 `version` + 变更日志 + 发布门禁；外部文件路径仅环境变量、无管理台写入口 |
| NFKC 归一改变既有匹配（全角/兼容字符） | 中 | 等价性测试覆盖全角样本；词表内不写全角字符 |
| Windows/网络盘 mtime 粒度 | 中 | `mtime + size` 双条件 |
| 静态全局状态影响并行测试 | 中 | 提供 `configure/resetForTest`，测试串行化该组 |
| 本次混入"单字误命中"修复导致 diff 不纯 | 中 | 单字修复拆为独立变更（D6） |

## 十二、待确认决策

| 编号 | 决策点 | 建议 |
| --- | --- | --- |
| D1 | 数据文件只放词表，还是连优先级/抑制也进数据 | 只放词表与版本；优先级/抑制留在代码（安全红线，改它必须评审） |
| D2 | 基线非法时启动失败是否可接受 | 可接受；无规则的静默降级比启动失败更危险 |
| D3 | 外部覆盖文件的定位 | 仅单实例排障；集群一致性由制品保证 |
| D4 | P1 是否就做 `routing_json.rulesVersion` | 不做，P2 再加可空字段，避免 5 处构造点兼容成本 |
| D5 | 团队词表是否本期合并 | 本期合并（只读同一份），否则漂移继续扩大 |
| D6 | "再见→追问"等单字误命中 | 独立变更，先加失败用例再修，不与外置混提 |

## 十三、评审记录（v0.2 回写）

### 架构视角（P0/P1/P2）

| 级别 | 结论 | 处置 |
| --- | --- | --- |
| P0 | 集群一致性：文件热更新只在单实例成立，多副本会出现同问不同判 | 已写为硬约束：覆盖文件仅单实例排障，集群随包发布（§9）；P3 接 Nacos |
| P0 | 治理缺失：谁能改、何时改、如何回滚没有闭环，热改可绕过评审 | 强制版本号 + eval 门禁 + 变更日志（§8/§9） |
| P1 | 历史消息无法归因到规则版本 | P1 先落日志与影子事件；`routing_json` 延到 P2（D4） |
| P1 | 单字误命中修复与外置混提会污染等价性对拍 | 拆为独立变更（D6） |
| P1 | 缺 L0 影子对比，外部覆盖上线无灰度手段 | P2 增加 ruleset 影子（新快照旁路记录，不改结果） |
| P2 | 缺按条件命中率指标，调词仍靠个案 | P2 接 Micrometer 计数（§7） |

### 技术可行性（P7 AI 应用工程师）

| 级别 | 结论 | 处置 |
| --- | --- | --- |
| P1 | 依赖方向：加载器必须在 `payroll-common`，不得反向依赖 `payroll-agent` 的 `FallbackRoutingRules` | 提取共享 `MarkerMatcher` 到 common，fallback 改为委托（§10 步骤 1） |
| P1 | `Options`/`Result` 是 record，主构造器变更会打断 4 处测试与调用点 | 保留 5 参构造器重载；`Result` 调用点一次性改完（§6） |
| P1 | 静态全局状态与并行测试冲突 | 提供 `configure/resetForTest`，该组测试串行（§11） |
| P1 | mtime 在该仓库常见的 Windows/NTFS 与网络盘上粒度不足 | `mtime + size` 双条件、原子替换（§5） |
| P2 | 每轮一次 stat 的系统调用开销 | 可忽略（<0.05ms）；快照不可变、读路径无锁（§5） |
| P2 | 严格 JSON 会阻碍未来加字段 | 有 `version` 字段做兼容判断，接受严格模式（§4） |
| P2 | `routeCacheUnsafe` 与 `decide` 重复读规则 | 单次 `current()` 取快照后传递，避免同轮两次 stat（§5） |

结论：**技术可行，无阻塞项；P1 项按上表处置后可开工。**

## 版本

| 版本 | 日期 | 内容 |
| --- | --- | --- |
| v0.1 | 2026-12-03 | 初稿：数据模型、加载、开关、测试、发布 |
| v0.2 | 2026-12-03 | 架构与技术双评审回写：集群一致性、治理、依赖方向、record 兼容、mtime、影子与指标分期 |
