# 知识库路由可运维性与语义开启规格 v0.1

- 状态：**草案，未实施**
- 日期：2026-12-03
- 关联：`docs/kb-routing-policy-spec.md`（本规格是其 §6.1 D12 / §8 / §9 的补充，不改变既有决策）、`docs/semantic-routing-remediation-spec.md`、`docs/kb-chat-integration-design.md`
- 硬约束：
  1. L0 决策在默认配置下必须与当前逐条一致；薪酬链路、工具集、缓存行为零改动。
  2. 薪酬词表 `PAYROLL_MARKERS` 与追问词表 `FOLLOW_UP_MARKERS` 是安全边界，**不允许外部文件覆盖**。
  3. 语义路由默认保持关闭；本规格只提供“可校准、可开启、可回滚”的路径，不改变默认值。
  4. 无数据库迁移、无新增 REST 接口、无前端改动；`routing_json` 结构不变。

## 1. 背景与目标

### 1.1 背景

2026-12-03 的路由评审确认了两件事：

- 路由分层本身符合业界形态（L0 规则 → L1 语义 → L2 小模型 → 兜底），不是设计问题；
- 真正的问题是**可运维性不一致**：兜底分桶规则已经外置为 JSON 并支持热更新，而知识库 L0 的同类词表仍写死在 Java 常量里（`KbChatIntent.java:14-32`、`KbRoutingPolicy.java:15-37`），改一个词就要发版。语义路由的校准阈值文件也一直缺失，语义层因此长期默认关闭（`docs/kb-routing-policy-spec.md:326` 明确记录“双人 κ 未到位前不落库”）。

这两个问题都不是“路由写错了”，而是“规则与数据无法低成本、可验证地演进”。

### 1.2 目标

| 编号 | 目标 | 可验证结果 |
| --- | --- | --- |
| G1 | L0 可运营词表外置，支持热更新与失败保留上一版 | 改词不发版；坏文件不影响对话 |
| G2 | 安全边界词表不可被外部覆盖 | 外部文件篡改 payroll/follow_up 时整份拒绝 |
| G3 | 语义阈值可校准、可审查、可回滚 | 产出带 digest/dim/指纹绑定的阈值文件 |
| G4 | 确定性路由回归进入 PR CI | L0 150 题在每次 PR 自动执行 |
| G5 | 任何配置异常都不阻断一轮对话 | 故障注入下请求成功率不下降 |

### 1.3 非目标

- 不新增路由器、不做模型训练或微调。
- 不做多租户自定义词表、不做管理台编辑界面。
- 不改变 `enabled=false` 时“规则关闭、仅关键词”的语义。
- 不在本规格内开启语义路由；是否开启是 D3 的独立决策。

## 2. 范围

### 2.1 本期做

1. 把 6 组**可运营词表**外置为 `routing/kb-policy.json`，保留 2 组**安全边界词表**在 Java 中。
2. 提供一个与 `FallbackRoutingRules` 同构的加载器：classpath 基线 + 外部文件覆盖 + mtime 热更新 + 失败保留上一版 + 指纹。
3. 提供语义阈值校准工具、标注协议与产物校验流程。
4. 把纯确定性的 L0 评测从 `eval` 标签中拆出，进入 PR CI。
5. 更新既有路由规格中与实现不一致的配置说明（如语义索引名默认值）。

### 2.2 本期不做

- 不替换 L1/L2，不改 `KbRoutePlanner` 优先级。
- 不把追问判定升级为语义相似度（P2 备选，未列入本期）。
- 不做线上自动调参；阈值仍由人或离线工具产出、经评审落库。

## 3. 现状

### 3.1 L0 词表

| 词表 | 位置 | 用途 | 安全敏感性 |
| --- | --- | --- | --- |
| `PAYROLL_MARKERS` | `KbChatIntent.java:14-17` | 薪酬一票终止 | **高**：误删会把核算问题送进 KB |
| `KB_MARKERS` | `KbChatIntent.java:19-24` | 关键词强制检索 | 中 |
| `CREATIVE_MARKERS` | `KbChatIntent.java:27-28` | 创作类不检索 | 中 |
| `KB_EXPLICIT_MARKERS` | `KbChatIntent.java:31-32` | 创作类显式要求检索时放行 | 中 |
| `ACTION_MARKERS` | `KbRoutingPolicy.java:15-18` | 行动词压制追问延续 | 中 |
| `EXPLICIT_MARKERS` | `KbRoutingPolicy.java:20-25` | 显式要求检索 | 中 |
| `FOLLOW_UP_MARKERS` | `KbRoutingPolicy.java:27-30` | 追问判定；**同时用于薪酬语义缓存安全判定** `routeCacheUnsafe`（:135-142） | **高** |
| `STRONG_OTHER_MARKERS` | `KbRoutingPolicy.java:33-37` | 短问句不按追问处理 | 中 |

调用方（生产代码三处，改词表会同时影响）：

- `payroll-agent/.../service/PayrollChatService.java:838`（本轮薪酬判定）与 `:844-845`（L0 决策）
- `payroll-agent/.../runtime/InternalTurnController.java:249`（预览/内部轮次薪酬判定）
- `payroll-agent/.../team/TeamIntentExtractor.java:81,157`（团队候选筛选）

### 3.2 已外置的对照实现

`FallbackRoutingRules` 已经验证了本规格要复用的模式：

- classpath 基线 `router/fallback-buckets.json`（`FallbackRoutingRules.java:39`）；
- 外部文件 `payroll.router.fallback.rules-file`（`PayrollAgentConfiguration.java:526-527`）；
- 按 mtime 热更新、解析失败保留上一版（`FallbackRoutingRules.java:77-98`）；
- 触发词 ASCII 词边界、中文子串（`:196-213`）。

本规格不直接复用该类的数据结构（分桶 vs 分组词表语义不同），只复用其**加载与降级契约**。

### 3.3 语义阈值

- 阈值文件只从 classpath `/routing/semantic-thresholds.json` 加载（`SemanticThresholds.java:26,54-63`），仓库中**不存在**该文件。
- 加载后校验模型 digest、维度、种子指纹（`SemanticThresholds.java:93-107`），任一不符则语义路由拒绝启用（`SemanticRouteClassifier.java:163-186`）。
- 当前回退到 `min-score=0.50`、`margin=0.05`（`application-common.yml:262-265`），语义层默认 `enabled=false`。
- 既有规格 D12 已明确：真实校准数据与双人 κ 未到位前不落库。本规格不推翻该决策，只补齐工具与流程。

### 3.4 评测与 CI

- 评测集：`payroll-tests/src/test/resources/routing/kb-routing-cases.json`，150 条。
- `KbRoutingEvalTest` 带 `@Tag("eval")` 且默认跳过（`KbRoutingEvalTest.java:27-41`），PR CI 明确排除 `eval`（`.github/workflows/ci.yml:22`）。
- 因此“L0 是否回归”目前只能靠人工在改动路由时手动加 `-Dpayroll.eval.routing=true`，没有强制门禁。

## 4. 方案设计

### 4.1 配置分级原则

按“改错的后果”而不是“是否像常量”来分级：

| 级别 | 内容 | 存放 | 可否热更新 |
| --- | --- | --- | --- |
| 安全边界 | `PAYROLL_MARKERS`、`FOLLOW_UP_MARKERS`（含薪酬缓存安全语义） | Java 常量（classpath JSON 中可见但只读） | 否 |
| 可运营 | KB/创作/显式/行动/强 OTHER 6 组词表 | `routing/kb-policy.json` + 外部覆盖 | 是 |
| 校准产物 | 语义 per-label 阈值与 margin | `routing/semantic-thresholds.json` | 否（随发布） |

理由：运营需要调的是“什么算制度问题”，不是“什么算工资问题”；把后者开放出去，等于把薪酬合规边界交给一个可被误改的配置文件。

### 4.2 L0 词表外置（P0）

#### 4.2.1 文件格式

新增 `payroll-common/src/main/resources/routing/kb-policy.json`：

```json
{
  "version": "2026-12-03.1",
  "locked": ["payroll_markers", "follow_up_markers"],
  "sections": {
    "payroll_markers": ["工资", "薪资", "薪酬", "核算", "个税", "社保", "公积金", "计算", "应发", "实发", "扣款", "工资条", "发薪", "发放", "打款", "入账"],
    "follow_up_markers": ["再", "继续", "接着", "还有", "它", "其", "这个", "那个", "上述", "上面", "刚才", "该", "前者", "后者"],
    "kb_markers": ["知识库", "制度", "规定", "条款", "手册", "指南", "流程", "政策", "年假", "请假", "休假", "报销", "差旅", "考勤", "加班", "调休", "入职", "离职", "转正", "培训", "福利", "权限", "目录", "分块", "检索", "召回", "topk", "top k", "rerank", "重建索引", "解析任务", "入库任务"],
    "creative_markers": ["诗", "歌词", "散文", "小说", "剧本", "创作", "续写", "文案", "故事"],
    "kb_explicit_markers": ["知识库", "制度", "规定", "条款", "手册", "指南", "文件", "资料", "检索", "引用"],
    "action_markers": ["执行", "开始", "生成", "导出", "取消", "重跑", "提交", "确认", "上传", "下载", "创建", "新建", "删除", "修改", "保存", "导入", "发布", "停止", "重新"],
    "explicit_markers": ["按知识库", "根据知识库", "按照知识库", "知识库里", "查知识库", "检索知识库", "按资料", "根据资料", "按照资料", "查资料", "参考资料", "按文档", "根据文档", "按照文档", "查文档", "参考文档", "搜索资料", "搜一下资料"],
    "strong_other_markers": ["视频", "写作", "文案", "翻译", "代码", "天气", "笑话", "计算", "导出", "下载", "生成", "作图", "画图", "你好", "您好", "谢谢", "多谢", "好的", "再见", "在吗", "哈哈"]
  }
}
```

外部覆盖文件（`payroll.chat.kb-policy.rules-file`）规则：

- 必须包含 `locked` 与 `sections`；
- `locked` 必须与基线完全一致；
- 6 组可运营词表必须全部提供（整份替换，不做逐组合并）；
- `payroll_markers` / `follow_up_markers` 可省略（继承基线），若提供必须与基线逐项一致；
- 任一校验失败：整份拒绝，保留上一版，**不做部分生效**。

#### 4.2.2 加载器与匹配语义

新增 `payroll-common/.../agent/KbLexicon.java`：

```java
record Snapshot(
    String version,
    String fingerprint,
    List<String> kbMarkers,
    List<String> creativeMarkers,
    List<String> kbExplicitMarkers,
    List<String> actionMarkers,
    List<String> explicitMarkers,
    List<String> strongOtherMarkers) {}

static void configure(String file, long checkMs); // 启动时调用一次
static Snapshot snapshot();                       // 每轮取一次，轮内不变
```

- **基线加载**：classpath 缺失或非法 → 启动失败（属于打包缺陷，不允许带病运行）。
- **外部加载**：启动时文件为空/缺失 → 使用基线并 WARN；文件存在但非法 → 使用基线并 ERROR + 指标（可用性优先）。
- **热更新**：每个快照请求最多每 `rules-check-ms`（默认 1000ms）检查一次 mtime；变化时解析、校验、原子替换；失败保留上一版。文件超过 64KB 直接拒绝。
- **原子替换**：运维必须“写临时文件 + rename”，禁止原地编辑；加载器读失败/半截 JSON 一律 LKG。
- **标准化**：`trim` + `toLowerCase(Locale.ROOT)`，拒绝空项、组内重复；保留现有**子串匹配**语义（含中文与 ASCII），不引入正则，避免 ReDoS。
- **指纹**：对 6 组可运营词表按固定顺序拼接后做 SHA-256，取前 12 位；启动与每次热更新写日志。`version` 仅用于人读，是否重载看 mtime。

`KbChatIntent` 与 `KbRoutingPolicy` 的改动：

- `PAYROLL_MARKERS`、`FOLLOW_UP_MARKERS` 保持 Java 常量；
- `matches` / `decide` 在入口取一次 `Snapshot`，轮内所有判定使用同一快照，避免一轮内前后半段用不同词表；
- `routeCacheUnsafe` 继续使用锁定的 `FOLLOW_UP_MARKERS`。

#### 4.2.3 装配与配置项

`PayrollAgentConfiguration` 在 `FallbackRoutingRules.configure(...)`（`:526-527`）旁新增：

```java
@Value("${payroll.chat.kb-policy.rules-file:}") String kbRulesFile,
@Value("${payroll.chat.kb-policy.rules-check-ms:1000}") long kbRulesCheckMs
...
KbLexicon.configure(kbRulesFile, kbRulesCheckMs);
```

`payroll-common/src/main/resources/application-common.yml` 在 `payroll.chat.kb-policy` 下新增：

```yaml
rules-file: "${PAYROLL_KB_POLICY_RULES_FILE:}"
rules-check-ms: "${PAYROLL_KB_POLICY_RULES_CHECK_MS:1000}"
```

不新增权限码、不新增接口、不新增表。

#### 4.2.4 行为等价

迁移必须满足：

1. 基线 JSON 与当前 Java 常量逐项一致；
2. `enabled=false` 路径在基线配置下与迁移前逐题一致；
3. 外部文件生效后，同一轮内所有判定使用同一快照；
4. 150 题评测在“基线”与“空外部文件”两种配置下结果完全相同。

### 4.3 语义阈值校准与开启（P1）

#### 4.3.1 为什么不能直接“生成阈值”

- 种子只有 90 条，直接在这 90 条上调参再在同一集合上评估，属于自评，无法证明泛化；
- 既有 D12 要求真实数据 + 双人 κ；没有 κ 就没有“标签可信”的前提；
- 影子日志按设计只存问题哈希不存原文（`SemanticRouteClassifier`/`SemanticShadowRecorder`），**不能直接拿来做标注**。

因此 P1 的交付物是“工具 + 流程 + 候选产物”，是否落库由 D3 决定；数据不到位时语义层继续关闭，这是可接受的现状，不阻塞对话。

#### 4.3.2 校准工具

新增 `payroll-tests/.../agent/SemanticThresholdCalibrationTest`（`@Tag("eval")`，需 Ollama）：

1. 读取 `routing/route-intents.json`（90 条）与可选 `routing/semantic-calibration-extra.json`（人工标注的真实问句）；
2. 使用与线上相同的 `OllamaEmbeddingClient` 与 `RouteIntentSeeds` 计算嵌入；
3. 留一法得到每条样本的 top1/top2 与 margin；
4. 扫描 `min-score ∈ [0.40, 0.95]`、`margin ∈ [0.00, 0.20]`，按标签选择满足以下约束的阈值：
   - 运行时采纳样本的准确率 ≥ 98%；
   - `kb_read ↔ other` 互误 ≤ 5%；
   - 覆盖率 ≥ 40%；
5. 无可行解时输出报告并保持 bootstrap 阈值；
6. 写出 `target/semantic-thresholds.candidate.json`，字段与 `SemanticThresholds` 对齐：

```json
{
  "model_digest": "sha256:...",
  "dim": 1024,
  "seed_fingerprint": "16 位十六进制",
  "calibration_version": "2026-12-xx.1",
  "coordinate_space": "cosine",
  "thresholds": {"kb_read": 0.56, "kb_admin": 0.60, "other": 0.58},
  "margin": 0.06,
  "metrics": {"accepted": 0, "accuracy": 0.0, "coverage": 0.0}
}
```

`model_digest`、`dim`、`seed_fingerprint` 必须由 Java 侧同一实现产出，禁止脚本复刻，避免与 `SemanticThresholds.validate` 漂移。

#### 4.3.3 标注与 κ

数据来源二选一，需 D3 确认：

- A（推荐）：经批准从 `chat_messages` 导出 150–200 条**非薪酬**真实问句，脱敏后标注；
- B：由内部用户提交 100 条真实问句，无需导出历史数据。

标注流程：

1. 两名标注人独立标注 `kb_read / kb_admin / other`；
2. 计算 Cohen's κ，要求 **κ ≥ 0.80**；
3. 分歧样本由第三人或双方复核裁决；
4. 只把“一致标签”的样本放入校准集，真实问句与 90 条种子分折，避免自评。

κ 不达标或数据量不足：**不生成最终阈值文件**，语义层保持关闭，记录结论并关闭本期该项。

#### 4.3.4 产物与开启流程

1. 候选文件经两人评审，复制为 `payroll-common/src/main/resources/routing/semantic-thresholds.json`；
2. 启动校验必须通过（digest/dim/指纹），否则语义层自动禁用并给出 reason code；
3. staging 开启 `semantic.enabled=true` + `shadow=true`，采样率 100%，连续观察 ≥ 7 天；
4. 抽查 ≥ 100 条非薪酬轮次，人工确认语义与 L0/L2 的分歧均合理；
5. 生产先单实例 canary（一个 runtime），再全量；
6. 任何阶段异常：`PAYROLL_ROUTER_SEMANTIC_ENABLED=false` 即回退，不需要改代码。

开启门槛沿用 `docs/kb-routing-policy-spec.md` §6.1 / §8.3：薪酬决策 50/50 零差异、`kb_negative` 误检索 ≤ 5%、路由 P95 < 300ms、每轮平均 `kb_search` ≤ 1.2。

### 4.4 回归与 CI（P2）

1. **拆分评测标签**：`KbRoutingEvalTest` 只覆盖 L0 + fixture，不访问网络，改为默认执行（去掉 `@Tag("eval")` 与系统属性跳过）；如未来需要真模型/ES 的全链路评测，另建 `KbRoutingRuntimeEvalTest` 保留 `eval` 标签。
2. **PR 门禁**：沿用 `.github/workflows/ci.yml:22` 的 `mvn -B -ntp -DexcludedGroups=integration,e2e,eval test`，L0 150 题随 PR 执行；不引入新的基础设施依赖。
3. **夜间**：保持现有 `schedule` 全量档；真模型/全链路评测仍需本机 Ollama + ES，明确为本地/自托管任务，不伪装成 GitHub 托管 CI 能跑。
4. **影子报告**：新增 `scripts/semantic-shadow-report.mjs`，只聚合哈希、标签分布与 L0/L1/L2 分歧率，用于漂移预警；不落原文，不用于标注。

### 4.5 可观测性

| 类型 | 名称 | 说明 |
| --- | --- | --- |
| 日志 | `[知识库][词典] 已加载：source=baseline\|file，version=…，fingerprint=…` | 启动与每次热更新 |
| 日志 | `[知识库][词典] 外部文件不可用，保留上一版：path=…，原因=…` | 解析/校验失败 |
| 指标 | `payroll.kb.lexicon.reload{result=ok\|invalid\|missing}` | 热更新结果计数 |
| 指标 | `payroll.kb.lexicon.info{version,fingerprint}` = 1 | 当前生效版本，便于多实例比对 |
| 指标 | `router_semantic_seconds`、`router_semantic_total{label,mode}` | 现有，不变 |
| 落库 | `routing_json.kb` | 不变；词典版本通过日志与指标关联 |

每轮路由日志保留现有 `policy/source/need_kb/kind`，不追加指纹，避免日志放大。

### 4.6 部署与回滚

| 变更 | 部署方式 | 回滚 |
| --- | --- | --- |
| 词表外置 | 随 jar 发布基线；外部文件挂载到所有 runtime 实例的同一路径 | 删除外部文件或置空 `rules-file`，回到基线；无需重启 |
| 语义阈值 | 阈值文件随 jar 发布 | 设 `PAYROLL_ROUTER_SEMANTIC_ENABLED=false`；或移除文件后重新发布 |
| CI 标签调整 | 代码变更 | 恢复 `@Tag("eval")` 并回滚 PR |

多实例要求：外部文件必须由同一份发布物分发到所有实例（共享卷或部署脚本），并在开启调词前确认所有实例日志中的 fingerprint 一致。

## 5. 架构师评估：可用性与风险

### 5.1 可用性设计原则

1. **L0 不引入外部依赖**：词表在进程内存，热更新只读本地文件；ES/Ollama/Nacos/DB 全挂也不影响 L0。
2. **失败只降级，不阻断**：外部文件坏 → LKG；语义层坏 → 回 L0+L2；两者都不会让一轮对话失败。
3. **整份原子生效**：不做逐组合并，避免“半新半旧”的中间态。
4. **安全边界不可运营**：payroll 与 follow-up 词表不接受外部覆盖，避免误配置改变薪酬判定或薪酬缓存安全。
5. **可回滚优先于可调**：任何调词都能用“删文件/置空配置”回退，无需发版。

### 5.2 故障模式表

| 编号 | 故障 | 检测 | 行为 | 对可用性影响 |
| --- | --- | --- | --- | --- |
| F1 | 外部文件不存在 | 启动/热更新 | 使用基线，WARN + `result=missing` | 无 |
| F2 | JSON 非法/半截 | 解析失败 | 保留 LKG，ERROR + `result=invalid` | 无 |
| F3 | 缺少可运营词表组 | 校验失败 | 整份拒绝，保留 LKG | 无 |
| F4 | 篡改 locked 词表 | 校验失败 | 整份拒绝，保留 LKG | 无 |
| F5 | 文件超大（>64KB） | 大小校验 | 拒绝，保留 LKG | 无 |
| F6 | 原地编辑导致瞬时半文件 | 解析失败 | 保留 LKG；下次 mtime 变化再试 | 无 |
| F7 | 多实例文件版本不一致 | `lexicon.info` 指纹 | 各实例按各自文件判定 | 行为可能不一致，需发布纪律 |
| F8 | 阈值文件与模型/种子不匹配 | 启动校验 | 语义层禁用，回 L0+L2 | 无（语义层本就可选） |
| F9 | 语义层超时/ES/Ollama 故障 | 现有熔断/异常 | 单轮 fail-open 回 L2 | 无 |
| F10 | classpath 基线缺失 | 启动加载 | 启动失败（打包缺陷，快速暴露） | 启动不可用，但可避免带病运行 |

### 5.3 性能与容量

- L0 每组词表约 10–30 项，8 组子串匹配，单轮 < 0.1ms；
- mtime 检查最多每 1s 一次（每轮一次系统调用），相对模型调用可忽略；
- 词表文件上限 64KB，快照常驻内存，无 GC 压力；
- 不新增网络调用、不新增线程池、不新增缓存条目。

### 5.4 一致性

- **进程内**：快照不可变，轮内一致；
- **实例间**：静态文件无法天然强一致，接受“发布窗口内短暂不一致”，通过 `lexicon.info` 指纹和发布检查收敛；
- **与语义层**：词表变更不触碰语义索引；阈值变更由 digest/指纹校验隔离，互不污染。

### 5.5 安全性

- 文件由运维账户持有，进程只读；启动时对 world-writable 文件打 WARN（不阻断）；
- 只做字面量匹配，不支持正则/表达式，**不存在 ReDoS 面**；
- 不接受任何凭据字段；加载器拒绝未知顶层字段，防止把密钥误塞进配置文件；
- 词表内容进入日志时只记录 fingerprint 与 version，不打印全量词表。

### 5.6 方案对比

| 方案 | 可用性 | 可运维性 | 风险 | 结论 |
| --- | --- | --- | --- | --- |
| 静态文件 + mtime 热更新（本方案） | 高：无外部依赖，失败 LKG | 高：改词不重启 | 多实例需发布纪律 | **推荐** |
| Nacos/配置中心 | 中：Nacos 故障时依赖本地快照 | 高 | 引入 L0 的外部依赖与权限面 | 不采用 |
| 存 DB | 低：L0 依赖数据库 | 中 | DB 故障直接拖垮路由 | 不采用 |
| 正则 DSL | 中 | 中 | ReDoS、可读性差 | 不采用 |
| 学习型路由器替换 L0 | 低 | 低 | 需要流量与标注，误判不可解释 | 不采用 |

## 6. 决策点 D1–D4

### D1 外置范围

| 选项 | 内容 | 结论 |
| --- | --- | --- |
| A（推荐） | 外置 6 组可运营词表；`PAYROLL_MARKERS`、`FOLLOW_UP_MARKERS` 留在 Java，外部文件不可改 | 安全边界与运营诉求兼顾 |
| B | 8 组全部外置 | 运维可改薪酬判定，违背硬约束，不接受 |
| C | 只外置 `KB_MARKERS` | 改动最小，但显式/行动词仍需发版，问题只解决一半 |

**推荐 A。** 影响面：`KbChatIntent`、`KbRoutingPolicy`、`PayrollAgentConfiguration`、`application-common.yml`、新增 `KbLexicon` 与资源文件。

### D2 外部文件分发方式

| 选项 | 内容 | 结论 |
| --- | --- | --- |
| A（推荐） | 单文件 + 每实例 mtime 热更新；生产用共享卷/部署脚本分发 | 与兜底分桶一致，零依赖 |
| B | 通过 Nacos 下发词表 | 需要额外权限与回退路径，L0 可用性受 Nacos 影响 |
| C | 只随 jar 发布，不热更新 | 仍需发版，未解决核心问题 |

**推荐 A。** 接受发布窗口内多实例短暂不一致，用 `lexicon.info` 指纹核对。

### D3 校准数据来源与是否开启语义层

| 选项 | 内容 | 结论 |
| --- | --- | --- |
| A（推荐） | 经批准导出 150–200 条脱敏真实问句；双人标注 κ ≥ 0.80；工具产出候选阈值；staging 影子 7 天后再决定开启 | 符合既有 D12，证据链完整 |
| B | 只用 90 条种子 + 150 题评测集自动调参 | 自评污染，无法满足 D12，不接受 |
| C | 不校准，长期维持 0.50 + 关闭 | 无新增风险，但语义层永远无法上线 |

**推荐 A；若数据授权无法获得，则落 C 并关闭本期该项。** 需要明确：标注负责人、数据授权范围、完成时间。

### D4 CI 范围

| 选项 | 内容 | 结论 |
| --- | --- | --- |
| A（推荐） | 纯 L0 的 150 题进 PR；真模型/全链路保留本地或夜间 | 无新增基础设施，门禁有效 |
| B | 真模型评测也进 PR | GitHub 托管环境无 Ollama/ES，成本与稳定性不可接受 |
| C | 维持手工执行 | 回归继续依赖自觉，不接受 |

**推荐 A。** 影响：`KbRoutingEvalTest` 去标签、CI 无需改命令。

## 7. 分期与任务清单

### P0 词表外置（预计 1.5 天）

| 编号 | 任务 | 验收 |
| --- | --- | --- |
| P0-1 | 新增 `routing/kb-policy.json`，逐项镜像现有 8 组词表 | 与 Java 常量逐项一致 |
| P0-2 | 新增 `KbLexicon`（基线/外部/LKG/指纹/大小与 schema 校验） | 单测覆盖 F1–F6 |
| P0-3 | `KbChatIntent`、`KbRoutingPolicy` 改为读取快照；锁定词表保持常量 | 现有单测不改断言即通过 |
| P0-4 | `PayrollAgentConfiguration` 与 yml 接入两个配置键 | 启动日志出现指纹 |
| P0-5 | 热更新与坏文件演练脚本/单测 | 2s 内生效；坏文件不改变判定 |
| P0-6 | 文档回写：本规格状态、`kb-routing-policy-spec.md` §9/§十 | 文档与代码一致 |

### P1 语义校准（预计 3 天 + 标注 0.5 天）

| 编号 | 任务 | 验收 |
| --- | --- | --- |
| P1-1 | `SemanticThresholdCalibrationTest`（留一法 + 扫描 + 候选 JSON） | 能产出通过 schema 的候选文件 |
| P1-2 | 标注模板与 κ 计算（脚本或测试） | 输入两份标注输出 κ 与分歧清单 |
| P1-3 | 真实问句样本集（D3 确认来源） | 150–200 条、脱敏、双人标注 |
| P1-4 | 候选评审与落库（仅在 κ 与门槛通过时） | `SemanticThresholds.validate` 通过 |
| P1-5 | staging 影子 7 天与开启决策 | 分歧抽查记录、回滚演练 |

### P2 回归闭环（预计 1 天）

| 编号 | 任务 | 验收 |
| --- | --- | --- |
| P2-1 | `KbRoutingEvalTest` 去 `eval` 标签，进 PR | PR 日志出现 150 题执行 |
| P2-2 | `semantic-shadow-report.mjs` 聚合脚本 | 输出标签分布与分歧率 |
| P2-3 | 文档补充多实例 fingerprint 核对步骤 | 部署手册可照做 |

## 8. 验证方式与 DoD

### 8.1 自动化

```bash
# 词表与加载器
mvn -o -pl payroll-tests -am test \
  -Dtest='KbLexiconTest,KbLexiconReloadTest,KbChatIntentTest,KbRoutingPolicyTest' \
  -Dsurefire.failIfNoSpecifiedTests=false

# L0 评测（P2 后随 PR 自动执行，无需系统属性）
mvn -o -pl payroll-tests -am test \
  -Dtest='KbRoutingEvalTest' \
  -Dsurefire.failIfNoSpecifiedTests=false

# 全量
mvn -o test
mvn -o -q -DskipTests package
```

### 8.2 手工演练

1. 启动 runtime，记录 `[知识库][词典]` 指纹；
2. 追加一个词到外部文件（原子 rename），≤2s 后同一问题判定变化；
3. 写入半截 JSON，判定保持上一版且日志 ERROR；
4. 尝试修改 `payroll_markers`，整份被拒；
5. 多实例场景核对 `lexicon.info` 指纹一致。

### 8.3 DoD

1. `mvn -o -q -DskipTests package` 通过。
2. `mvn -o test` 通过；150 题在基线与外部文件两种配置下一致。
3. F1–F6 故障注入全部通过，请求成功率无下降。
4. 语义层若未开启：记录 D3 结论与原因；若开启：staging 影子、分歧抽查、回滚演练齐备。
5. 文档回写完成；未验证项在汇报中逐条说明原因。
6. 未获授权不 commit / push / 建 PR。

## 9. 风险与非目标

| 风险 | 影响 | 应对 |
| --- | --- | --- |
| 外部词表误删导致召回下降 | 制度问题不检索 | `kb_markers` 非空校验 + 150 题回归 + 多实例指纹核对 |
| 多实例文件版本不一致 | 同问题不同判定 | 发布纪律 + `lexicon.info` 监控 |
| 原地编辑产生半文件 | 瞬时加载失败 | LKG + 原子 rename 要求 |
| 词表调优影响团队候选 | 团队选角偏差 | 评测集含 `mixed`/`team` 场景，调词后复跑 |
| 校准集过小或标注偏差 | 阈值上线即误判 | 留一法 + 双人 κ + staging 影子 |
| 阈值文件与模型/种子漂移 | 语义层静默禁用或误判 | digest/dim/指纹强校验，失败即禁用 |
| PR 增加 150 题耗时 | CI 变慢 | 纯内存执行，实测 < 1s |

非目标：多租户词表、管理台编辑、在线自动调参、追问判定语义化、学习型路由器。

## 10. 可执行性自检

| 检查项 | 结果 |
| --- | --- |
| 每个改动点是否指到现有文件/行号 | 是（见 §3、§4.2.3） |
| 新增配置键是否与现有命名一致 | 是：`payroll.chat.kb-policy.*` / `PAYROLL_KB_POLICY_*` |
| 是否引入新依赖/新表/新权限码 | 否 |
| 失败路径是否都有明确行为 | 是（§5.2 F1–F10） |
| 是否有可自动执行的验收命令 | 是（§8.1） |
| 是否与既有 D12 冲突 | 否：未推翻“无 κ 不落库”，只补工具与流程 |
| 未确认决策是否已隔离 | 是：D1–D4 未确认前不进入实现 |

> 状态：D1–D4 已随“开始实施”确认（D1 外置 6 组运营词表、锁定薪酬与追问；D2 单文件 + mtime 热更新；D3 有真实数据走 A，否则落 C 保持语义层关闭；D4 纯 L0 评测进 PR）。P0、P2 与 P1 工具部分已实施，P1 的数据/落库/影子开启按 D3 现状挂起。

## 11. 实施记录（2026-12-03）

### 11.1 已完成

| 任务 | 产物 | 验证 |
| --- | --- | --- |
| P0-1 | `payroll-common/src/main/resources/routing/kb-policy.json`，`version=2026-12-03.1`，`locked` 锁定薪酬/追问两组 | `KbLexiconTest` 校验基线与常量逐项一致 |
| P0-2 | `KbLexicon`：整文件替换、64KB 上限、SHA-256 12 位指纹、未知字段/空项/重复项拒绝、LKG、mtime 热更新 | `KbLexiconTest`（8）+ `KbLexiconReloadTest`（4） |
| P0-3 | `KbChatIntent`、`KbRoutingPolicy` 改读快照；`PAYROLL_MARKERS`、`FOLLOW_UP_MARKERS` 仍为常量 | 既有 `KbChatIntentTest`（3）、`KbRoutingPolicyTest`（8）断言未改即通过 |
| P0-4 | `PayrollAgentConfiguration#agentRouter` 注入 `rules-file`/`rules-check-ms`；`application-common.yml` 新增两键 | 启动日志输出 source/version/fingerprint |
| P0-5 | 热更新与坏文件由 `KbLexiconReloadTest` 覆盖（mtime、坏 JSON、篡改 locked、删文件均保留 LKG） | 4 项全绿 |
| P2-1 | `KbRoutingEvalTest` 去掉 `@Tag("eval")` 与系统属性跳过，改纯内存；新增“外部镜像文件与基线同指纹同结果”用例 | 4 项全绿，随 PR 执行 |
| P2-2 | `scripts/semantic-shadow-report.mjs`：按天聚合事件，输出标签分布、L0/L1 重叠率、语义不可用数、L2 用量、延迟分位与 digest/指纹分布，只读哈希 | 合成事件冒烟通过（文本与 `--json`） |
| P1-1 | `SemanticThresholdCalibrationTest`（`@Tag("eval")`）：留一法 + 网格扫描 + 约束 + 候选 JSON，复用 Java 侧 digest/指纹 | 编译通过；需 Ollama 且显式 `-Dpayroll.eval.calibrate=true` 才执行 |
| P1-2 | `scripts/annotation-kappa.mjs`：双份 JSONL → Cohen's κ、分歧清单，κ 不达标退出码 1，输入非法退出码 2 | 完全一致（κ=1.0000，退出 0）、已知分歧（κ=0.6364，退出 1）、缺样本（退出 2）三例通过 |
| P0-6/P2-3 | 本文档与 `docs/kb-routing-policy-spec.md` §9/§10 回写；多实例指纹核对步骤见 §4.6 | — |

### 11.2 按 D3 挂起

| 任务 | 结论 |
| --- | --- |
| P1-3 真实问句样本集 | 无获授权的脱敏真实问句来源，未生成；不把 90 条种子或影子哈希当校准集 |
| P1-4 候选阈值落库 | 未产出 `routing/semantic-thresholds.json`；语义层维持 `PAYROLL_ROUTER_SEMANTIC_ENABLED=false` |
| P1-5 staging 影子 7 天 | 语义层未开启，无影子开启动作可做 |

开启前置条件（未变）：150–200 条脱敏真实问句、双人标注 κ ≥ 0.80、候选文件通过 `SemanticThresholds.validate`、staging 影子 ≥ 7 天分歧抽查。任一缺失则保持关闭，不阻塞 L0 对话。

### 11.3 验证命令

```bash
# 词表与加载器（纯内存）
mvn -o -pl payroll-tests -am test \
  -Dtest='KbLexiconTest,KbLexiconReloadTest,KbChatIntentTest,KbRoutingPolicyTest' \
  -Dsurefire.failIfNoSpecifiedTests=false

# L0 评测（已随 PR 默认执行，无需系统属性）
mvn -o -pl payroll-tests -am test \
  -Dtest='KbRoutingEvalTest' -Dsurefire.failIfNoSpecifiedTests=false

# 语义校准（需本机 Ollama）
mvn -o -pl payroll-tests -am test \
  -Dtest='SemanticThresholdCalibrationTest' -Dpayroll.eval.calibrate=true \
  -Dsurefire.failIfNoSpecifiedTests=false
```

### 11.4 未验证项

- 语义校准与 κ 的真实数据链路：无授权数据集，未执行；工具本身已编译、κ 脚本已用合成样本验证。
- 多实例 `lexicon.info` 指纹一致性：需真实多实例环境，本机单实例未演练；部署侧按 §4.6 执行。
