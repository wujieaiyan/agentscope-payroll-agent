# 语义路由整改实施规格（v0.3）

- 依据：`docs/kb-routing-policy-spec.md` §6.1 语义路由（L1）；2026-11-28 代码评审（P0-A…P2-J）
- 版本说明：
  - v0.1（评审同批提出的三档计划）未入库；
  - v0.2 按 8 条工程意见修订——4 条会改错或改不到根因，4 条缺触发条件，并调整执行顺序为「观测先行」；
  - v0.3 按 PM + 架构复审回写 5 项：投资顺序、产品指标与错误成本、标注闭环、影子事件链、多实例索引隔离（见 §0.1）。
- 现状：默认关闭（`payroll.router.semantic.enabled=false`），下列改动全部落在默认关闭路径，不改变线上行为
- 估算：阶段 A（决策）3–4 人日；阶段 B（开量）3.5–4 人日；合计 6.5–8 人日，单人 + AI 协作（观察期按日历时间另计）
- 状态：**阶段 A（S0–S5）代码已实施（2026-11-28），默认仍关闭**；B 阶段开量仍取决于 D2/真实校准与影子期观察（见 §13/§14）

---

## 0. 修订对照（8 条）

| # | v0.1 原计划 | 本版修订 | 原因 |
| --- | --- | --- | --- |
| 1 | 每标签 3 次 filter 查询取 top1 | 单查询 collapse（`label` 已是 `keyword`）；种子扩到千级再评估内存矩阵或 `_knn_search` | 3 次查询不减少逐条 cosine 打分（90 次 → 仍 90 次），只多 2 个 RTT |
| 2 | 启动 warmup 测 p95×2，超时下限 500ms | warmup 只做缓存，不参与可用性判定；预算由影子期实测 p95 决定，默认仍 150ms | 单样本算不出 p95；预热失败会把「冷启动慢」固化成永久关闭（与 S4 冲突） |
| 3 | 种子 JSON SHA-256 作 version | 指纹 = 种子内容 + label 集合 + 模型 digest + 维度 + 打分脚本 | Ollama tag 可变（同名换权重），JSON 覆盖不到代码常量 |
| 4 | 每类约 70 条校准 + PR 曲线定阈值 | 校准集按 L0 入口过滤；独立 holdout；Wilson/bootstrap 置信区间；阈值文件绑定模型 digest 与种子指纹 | 入口不一致会让阈值失真；70/类撑不起 0.95；同集调参 + 评测双重过拟合 |
| 5 | `ready` 改可变量，复用 `EmbeddingCircuitBreaker` | 独立生命周期状态机 + 单飞后台重建 + 旧实例继续服务；breaker 只负责快速失败 | 类不是 Spring Bean、构造私有；breaker 不提供恢复探测；恢复瞬间重建会打爆 Ollama/ES |
| 6 | 索引名带维度 + 别名切换 | 索引名与 mapping 带模型 digest + 种子指纹，启动校验 dims；不引入别名，旧索引不自动删除、由清理任务延迟回收（v0.3 修订，见 §6.2） | 同维不同模型会静默复用旧向量；90 条种子的别名切换是过度设计；而「删旧建新」在双实例并存时会互删 |
| 7 | `Decision` 扩 `model/seedVersion/runnerUpLabels` | 只扩合并点真正消费的字段 + 原因码；P2-H 单独立项；`chat_routing` schema 同步迁移 | 无消费方即死字段；薪酬一票否决发生在 L0，扩 `Decision` 解决不了 |
| 8 | （v0.1 未单列） | 配置启动 fail-fast，替换静默 clamp；新增影子/灰度开关 | 非法阈值静默回退与「配置错误必须可见」冲突 |

顺序修订：指标与影子（S0）提前到第一位；阈值校准（S3）以影子数据为依据，不再凭种子自评。

### 0.1 v0.3 复审增补（5 项）

| # | 复审发现 | 回写位置 | 关键变化 |
| --- | --- | --- | --- |
| V1 | 工程批次先于证据，约 4 人日花在开量决策之前 | §4 | 拆「阶段 A 决策」（S0+S3）与「阶段 B 开量」（S1/S2/S5/S4）；B 以 D2 为闸门 |
| V2 | 缺产品目标与错误成本，只有单一 precision 门槛 | §1.1、§3 D2 | 产品指标基线表 + 错误成本矩阵 + 双门槛 |
| V3 | 影子采样与「不落原文」矛盾，标注无闭环 | §8.2.1 | 采样率、脱敏、标注规范、双人 κ、保存与保留期 |
| V4 | 影子只有聚合指标，做不出混淆矩阵 | §5.3.1、§5.4 | 逐轮事件 schema、采样、旁路异步、两个调用点 |
| V5 | `deleteStale` 在双实例/蓝绿并存时互删索引 | §6.2、§9.2 | 索引按指纹隔离，取消跨版本删除，旧索引延迟清理 |

---

## 1. 目标与非目标

### 目标（按优先级）

1. **产品收益**：降低误检索与漏检索，且不恶化对话首字延迟与单轮成本；指标见 §1.1。
2. **生效**：改种子、label 集合、模型或维度必然触发重建，不依赖人工递增 version。
3. **可解释**：每次判定可回溯 `source / modelDigest / seedFingerprint / 阈值 / 落选标签`。
4. **可度量**：参与率、`unavailable` 率、超时率、margin 分布、label 分布、precision/recall。
5. **可恢复**：ES 或 Ollama 暂时不可用后自愈，不需要重启进程；重建期间查询不断流。
6. **有校准**：阈值来自独立校准集与 holdout，不以种子自评代替真实分布。

### 1.1 产品指标与错误成本（基线待影子期测得）

| 指标 | 定义 | 现状基线 | 开量目标 | 说明 |
| --- | --- | --- | --- | --- |
| 误检索率 | `need_kb=true` 但本轮答复未引用任何检索片段，且用户下一轮改写或重问 | 待测 | 不高于现值，且 ≤ 5% | 语义层不得恶化 |
| 漏检索率 | 判不检索，但用户下一轮显式追问制度/流程 | 待测 | 不高于现值 | 由 `kb_read` recall 兜底 |
| 语义参与率 | 可评估轮次中 semantic 返回 confident 的占比 | 0 | 记录即可 | 回答「开了等于没开」 |
| 首字延迟 P95 | 对话首字延迟 | 现有 SLO | 不退化 | 影子必须旁路异步 |
| 单轮额外成本 | 每轮 embed 调用次数与耗时 | 0 | ≤ 1 次 embed | 优先复用召回已算向量 |

错误成本矩阵（D2 拍板依据；权重为建议，可调）：

| 错误 | 典型后果 | 成本权重 | 对应门槛 |
| --- | --- | --- | --- |
| `kb_admin` 误判（普通问答 → 管理意图） | 问题被当管理操作处理，风险最高 | 5 | `kb_admin` precision ≥ 0.98 |
| `kb_read` 误判（无关问题 → 检索） | 检索噪声、延迟、答非所问 | 2 | 全局 precision ≥ 0.95 |
| 漏检索（该查未查） | 用户拿不到制度，需追问或放弃 | 1 | `kb_read` recall ≥ 0.90 |
| `other` 误 veto（该查判不查） | 等同漏检索但更隐蔽 | 1 | `other` 误 veto ≤ 2% |

基线与目标值在阶段 A 影子报告中确认；D2 拍板前不写死具体数字，避免用猜测值当验收线。

### 非目标（本期不做）

- 不改 L0 规则与「薪酬优先」语义；不引入第二套路由模型；不做在线学习。
- 不改变默认关闭状态；开量需影子数据达标 + 单独授权。
- 不重构记忆召回链路，只复用其 breaker 与向量缓存能力。

---

## 2. 约束与红线

- 失败一律 fail-open 回 L2；任何异常不得阻塞或改变既有 L0 安全网。
- 异常分支按类型判断，不按消息文本。
- 日志默认不落用户原文：只打长度、label、score、margin；原文仅 DEBUG 且默认关。
- 阈值文件进 classpath，随版本发布；不新增表、不改数据库。
- 每批合并前：全量测试绿 + 文档回写 + 默认关闭路径行为不变。

---

## 3. 决策前置（D1–D4）

| 编号 | 决策 | 选项 | 建议 | 影响 |
| --- | --- | --- | --- | --- |
| D1 | top1 检索实现 | A collapse（本期）/ B 本地矩阵（千级）/ C `_knn_search` | **A**；种子过千再评估 B | A 改动最小且结果可对拍；B 需重做索引装载与前热度量 |
| D2 | 校准与开量门槛（双门槛 + 成本矩阵，见 §1.1） | 自定义 | holdout：全局 precision ≥ 0.95、`kb_read` recall ≥ 0.90、`kb_admin` precision ≥ 0.98、`other` 误 veto ≤ 2%；影子 ≥ 2 周或 ≥ 5k 个可评估轮次 | 决定阶段 B 是否启动与 S6 验收线；成本权重按 §1.1 拍板 |
| D3 | P2-H 薪酬一票否决 | 改 / 不改 | **本期不改**；影子统计「被吞轮次」占比，另立项 | 改 L0 会动薪酬安全网，越界 |
| D4 | 阈值坐标与粒度 | 原始 cosine / 归一化 | 原始 cosine；按 label 独立阈值；margin 仍用原始 top1−top2 分差 | 避免不同阈值下 margin 不可比；阈值文件须标注坐标空间 |

D4 补充：判定规则为「top 标签分数 ≥ 该 label 阈值」且「top1 − top2 ≥ margin」；不做分数除以阈值后再比 margin，后者会让阈值漂移改变 margin 语义。

---

## 4. 批次总览（按决策价值分两阶段）

| 阶段 | 批次 | 内容 | 依赖 | 估算 |
| --- | --- | --- | --- | --- |
| A 决策 | S0 | 指标、日志降级、影子事件链 | 无 | 1 天 |
| A 决策 | S3 | 校准集、阈值建议、eval 接入 | S0（沿用现状 90 条种子与现状索引） | 2–3 天 |
| B 开量 | S1 | 指纹与自举（含模型 digest、指纹索引隔离） | D2 达标 | 1 天 |
| B 开量 | S2 | top1 检索与打分（collapse） | S1 | 0.5–1 天 |
| B 开量 | S5 | 契约、配置治理与索引校验 | S2 | 0.5 天 |
| B 开量 | S4 | 生命周期与自愈 | S1（可与 S2/S5 并行） | 1.5 天 |
| 可选 | S6 | 影子复盘与灰度开量 | A、B 完成 | 0.5 天（不含观察期） |

**阶段 A 只回答一个问题：语义层是否值得开量。** 用现状种子、现状索引与现状阈值采集逐轮影子事件，产出校准集、阈值建议与产品指标基线；阶段 A 不合并 S1/S2/S4/S5。

进入阶段 B 的条件：D2 达标，或产品书面接受风险并限定灰度范围。阶段 B 才处理「可运维」——指纹自举、规模、自愈、契约与索引校验。

执行顺序：**阶段 A（S0 → S3）→ D2 拍板 → 阶段 B（S1 → S2/S5/S4）→ S6 灰度**。若阶段 A 结论是「语义层无增益」，直接关闭并归档数据，不进入阶段 B。

---

## 5. S0：指标、日志与影子模式

### 5.1 问题

当前只有一条 INFO（label/score/margin/耗时/问题前 80 字），无法回答「语义层到底参与了多少轮、失败多少、判错多少」；且原文进日志与 PII 要求冲突。

### 5.2 改动清单

| 文件 | 改动 |
| --- | --- |
| `payroll-common/.../agent/SemanticRouteClassifier.java` | 判定结果与耗时接入指标；日志降级为长度 + label/score/margin |
| 新增 `payroll-common/.../agent/SemanticRouteMetrics.java` | 四个计量器 + label 分布 |
| 新增 `payroll-common/.../agent/SemanticShadowRecorder.java` | 逐轮影子事件：有界队列 + 异步 JSON 行日志；采样、盐化哈希、保留期 |
| `application-common.yml` | 新增 `payroll.router.semantic.shadow`（默认 false，仅在 `enabled=true` 时有意义）与 `shadow-sample-rate`（默认 0.1） |
| `payroll-agent/.../service/PayrollChatService.java:801` | shadow=true 时只记录、不把 `Decision` 交给 `KbRoutePlanner.plan`；发影子事件 |
| `payroll-agent/.../runtime/InternalTurnController.java:274` | 同上，两个入口事件 schema 必须一致 |

### 5.3 指标定义

| 指标 | 类型 | 标签 | 用途 |
| --- | --- | --- | --- |
| `payroll.router.semantic.attempts` | Counter | `outcome=confident/uncertain/unavailable`, `label` | 参与率、unavailable 率 |
| `payroll.router.semantic.reason` | Counter | `reason`（超时/ES/模型/无命中） | 归因 |
| `payroll.router.semantic.latency` | Timer（p50/p95/p99） | — | 定预算、发现排队 |
| `payroll.router.semantic.margin` | Histogram | `label` | 阈值校准与漂移 |
| `payroll.router.semantic.unavailable_ratio` | Gauge（滚动窗口） | — | 开量门槛看板 |

### 5.3.1 影子事件（逐轮）

聚合指标做不出混淆矩阵，必须落逐轮事件。字段固定如下，两个调用点共用同一 recorder：

| 字段 | 内容 | 用途 |
| --- | --- | --- |
| `request_id` | 对话轮次 ID | 关联 L0/L2、最终答复与标注样本 |
| `ts` | ISO-8601 | 时间切片与漂移分析 |
| `question_hash` | 固定盐 SHA-256 前 16 位 | 去重与标注索引，不可逆 |
| `l0` | `{decision, forced}` | 校准样本入口过滤依据 |
| `semantic` | `{label, score, margin, confident, reason_code}` | 阈值校准输入 |
| `l2` | `{need, kind, source}` | 对照基线 |
| `final` | `{need_kb, source, latency_ms}` | 线上真实结果 |
| `env` | `{seed_fingerprint, model_digest, threshold_version}` | 归因 |

约束：

- **旁路异步**：决策完成后入队（有界 1024，满则丢弃并计数），不进入 embed 等待链；影子开启不得改变首字延迟。
- **默认不落原文**：需要人工标注时按 `request_id` 从受控原文池取（§8.2.1），事件本身不含问题文本。
- **确定性采样**：按 `hash(request_id + 盐)` 取模，默认 10%，同一轮不重复；开量前可临时调高。
- **单一口径**：recorder 与指标由同一结果对象驱动，禁止两处各拼字段。
- **保留期**：JSON 行按天滚动，保留 30 天，仅运维与标注人可读，到期自动删除。

### 5.4 验收

- 单测覆盖：confident / 低置信 / 异常三类计数的标签正确。
- `enabled=true && shadow=true` 时 `KbRoutePlanner.plan` 收到 null 语义结果，决策与纯关闭时逐字节一致（回归用例）；`enabled=false` 时不得初始化任何外部客户端。
- 影子事件 schema 快照测试：字段集合与类型固定；同一 `request_id` 只落一条；采样率偏差在 ±2% 内。
- 影子开启前后首字延迟 P95 增量 < 10ms（本地基准 + 灰度观测各一次）。
- 日志与事件中不出现用户原文（断言只含哈希、长度与分数）。

### 5.5 回滚

`payroll.router.semantic.enabled=false` 即回到现状；指标为纯增量，无副作用。

---

## 6. S1：指纹与自举

### 6.1 问题

自举条件是 `count(version, model) != expected`，version 由人工维护；改种子忘改 version、回退旧 version、同名 tag 换权重都会导致「永不重建」或「复用旧索引」。

### 6.2 改动清单

| 文件 | 改动 |
| --- | --- |
| `payroll-common/.../agent/RouteIntentSeeds.java` | 新增 `fingerprint()`：SHA-256(规范化种子 JSON + KB_LABELS + dim + 打分脚本常量) 前 16 位；`version` 字段保留为人可读标签，仅作日志 |
| `payroll-common/.../memory/OllamaEmbeddingClient.java` | 新增 `modelDigest()`：读 `/api/tags` 的 `digest`，只读一次并缓存；`available()` 保持按 tag 名判断，digest 用于指纹 |
| `payroll-common/.../agent/RouteIntentStore.java` | 索引名改为 `payroll-route-intents-{dim}-{digest8}-{seed8}`，**每个指纹独立索引**；文档 ID 与 `label_version` 用指纹；`count(fingerprint, model)` 自举；**取消 `deleteStale` 跨版本清理** |
| `application-common.yml` | 说明 version 字段不再参与重建判断；索引名模板可覆盖（仅回滚用） |

**为什么取消 `deleteStale`（v0.3 修订）**：原实现按「本进程指纹」保留、删除其余文档。双 runtime 实例或蓝绿发布并存时，老版本会把新版本刚写入的文档删掉，两边反复互删。指纹隔离后每个版本各写各的索引：同指纹并发重建是幂等写入，不同指纹互不影响；旧索引由清理任务在「无实例引用且超 7 天」后删除，清理动作登记到实施记录，不做运行期自动删除。

### 6.3 触发矩阵

| 变化 | 是否重建 | 依据 |
| --- | --- | --- |
| 种子问句增删改 | 是 | 种子内容进指纹 |
| label 集合变化 | 是 | KB_LABELS 进指纹 |
| 模型 tag 不变但权重更新 | 是 | digest 进指纹 |
| 维度或打分脚本变化 | 是 | 常量进指纹 |
| 仅人可读 version 字段变化 | 否 | 只影响日志 |

### 6.4 验收

- 回归用例：改种子不改 version → 启动重建一次；重放同一内容 → 不重建。
- 同名 tag 换 digest（mock `/api/tags`）→ 默认重建。
- 重建失败时旧指纹文档保留，分类继续可用（fail-open 到旧索引或 L2，二者取简单者并在本批定案）。
- **双指纹并存演练**（v0.3）：实例 A 用指纹 F1、实例 B 用指纹 F2 先后启动，断言两个索引都在、双方命中各自索引、无删除请求发出；随后停掉 A，F1 索引仍在（不自动删）。
- **同指纹并发重建**：两个实例同 F 同时启动，断言对同一 `_id` 的写入幂等、`count(fingerprint, model)` 最终等于种子数、无版本冲突异常上抛。

### 6.5 回滚

指纹计算失败时退回人工 version + 数量比对，并打 ERROR 指标；不阻塞启动。

回滚到固定索引名（v0.3 限制）：**仅当确认单实例运行时**才允许通过配置把索引名模板覆盖为固定名并手工清理旧索引；多实例/蓝绿环境下退回固定名会重新触发 §6.2 的互删问题，必须先在实施记录里排空其它实例，否则不得回滚。索引名模板的覆盖开关只保留到 V5 风险关闭为止。

---

## 7. S2：top1 检索与打分

### 7.1 问题

`top(limit = 全部种子)` 对 90 条全量打分并回传全部 hit；种子线性增长后成本线性上升，而 `decide()` 实际只需要每标签最高分。

### 7.2 改动清单

| 文件 | 改动 |
| --- | --- |
| `RouteIntentStore.java` | `topPerLabel(version, model, vector, labels)`：单查询 `collapse(field=label)` + `script_score`；保留每个 label 的 top1 与全局 top2 摘要 |
| `SemanticRouteClassifier.java` | `decide()` 入参改为每标签最高分 + top2 摘要；`Decision` 至少保留 `top1Label/top1Score/top2Label/top2Score` 供日志与 S5 契约 |

### 7.3 验收

- 对拍：同一向量、同一索引，`topPerLabel` 与旧全量 `top` 得出的 label/margin 完全一致（浮点误差 < 1e-6）。
- 基准：90 条与 900 条种子各跑 200 次，记录搜索 p95 与命中数；900 条时计算量仍为 900 次 cosine，作为「何时转内存矩阵」的触发依据。
- ES 7.17 collapse 与 script_score 组合需在真实索引上验证一次并留记录。

### 7.4 回滚

保留旧 `top` 方法与开关 `payroll.router.semantic.top-mode=full|collapse`，默认 collapse；异常时切回 full。

---

## 8. S3：校准集与阈值

### 8.1 问题

绝对阈值（cosine 0.50 / margin 0.05）未校准；`SemanticRouteClassifier.decide()` 只要求 top ≥ minScore 且 margin ≥ minMargin，没有目标拒绝率；而语义层只在 L0 为 `NONE / CANDIDATE_BOUND / FORCE_KEYWORD` 时被调用（`KbRoutePlanner.java:23`），校准集若不按同一入口过滤，阈值与线上表现必然不一致。

### 8.2 数据集

- 位置：`payroll-tests/src/test/resources/routing/semantic-calibration.jsonl`
- 规模：200–300 条；三类各 ≥ 60，另含硬负例（含「制度/流程」但不是制度问题）与多意图样本。
- 字段：`question / label / l0_decision / split(train|holdout) / source(real|seed|synthetic)`
- 来源：影子期真实问题采样 + 现有种子 + 人工边界样本；采样、脱敏、标注与质检流程见 §8.2.1；`real` 占比 ≥ 30% 才可开量。

#### 8.2.1 采样与标注闭环

影子事件默认不落原文（§5.3.1），因此标注必须走「事件 → 受控原文池 → 标注 → 脱敏入库」链路：

| 环节 | 规则 | 归属 |
| --- | --- | --- |
| 采样 | 从影子事件按 `request_id` 分层抽样：每个 label 的 confident / uncertain 各半；每日 ≤ 200 条；优先取「用户下一轮重问或改写」的高风险样本 | 后端 |
| 原文获取 | 按 `request_id` 从受控原文池读取；仅标注人与运维有权限；原文池加密存储、保留 14 天、禁止导出 | 运维 |
| 标注规范 | `kb_read`=需检索制度/流程才能回答；`kb_admin`=要求新增/删除/改知识库或文档管理；`other`=与知识库无关（含薪酬、闲聊、创作）。先共同标注 50 条固化边界决策树 | 产品 + 标注人 |
| 质检 | 双人独立标注，Cohen's κ ≥ 0.7；分歧由产品裁决；另抽检 10% 复核 | 产品 |
| 入库 | 问题归一化后去重；`split` 按时间切分（后 20% 作 holdout），禁止随机切分导致同义泄漏；标注文本脱敏后入库 | 后端 |

没有完成 §8.2.1 的链路，不得用影子报告下「开量」结论；标注样本与原始事件按保留期删除，仓库只留脱敏后的校准集。

### 8.3 阈值文件

`payroll-common/src/main/resources/routing/semantic-thresholds.json`：

```json
{
  "model_digest": "sha256:…",
  "dim": 1024,
  "seed_fingerprint": "…",
  "calibration_version": "2026-12-01.1",
  "coordinate_space": "cosine",
  "thresholds": { "kb_read": 0.0, "kb_admin": 0.0, "other": 0.0 },
  "margin": 0.0
}
```

启动校验：`enabled=true` 时 digest / dim / seed_fingerprint 任一不匹配 → 拒绝启用并输出原因码，不得静默套用旧阈值。

### 8.4 校准步骤

1. 按 `l0_decision ∈ {NONE, CANDIDATE_BOUND, FORCE_KEYWORD}` 过滤样本，报告被排除数量；被排除样本只在影子报告中统计，不参与阈值学习。
2. 在 train 上对每个 label 画 PR 曲线，取「precision ≥ 0.95 时 recall 最高」的点为该 label 阈值；margin 取 holdout 上满足整体 precision 目标的最小值。
3. 在 holdout 上输出每个 label 的 precision/recall 与 Wilson 95% 区间；样本量不足时明确标注「CI 过宽，不可开量」。
4. 结果写入阈值文件；同批提交 `@Tag("eval")` 的校准测试，阈值变更必须重跑并输出数字。

### 8.5 验收

- `SemanticThresholdEvalTest`（`eval` 标签，默认不跑）：holdout precision ≥ 0.95、`kb_admin` recall ≥ 0.9；不达标时失败并打印混淆矩阵。
- 启动时 digest 不匹配 → 状态为 disabled，reason 指标可见，日志给出期望/实际值。
- 校准集与阈值文件均绑定 `calibration_version`，便于回退上一版。

### 8.6 回滚

删除阈值文件并置 `enabled=false`；或回退到上一版 `calibration_version`（保留最近两版）。

---

## 9. S4：生命周期与自愈

### 9.1 问题

`SemanticRouteClassifier` 构造私有、`ready` 为 final，启动时任一步失败即永久 disabled；`EmbeddingCircuitBreaker` 只在记忆召回启用，语义路由两个客户端都没接。ES/Ollama 启动瞬间不可用会让语义路由在整个进程生命周期内关闭。

### 9.2 设计

- 新增 `SemanticRouteLifecycle`（Spring 组件，位于 `payroll-common` 配置装配侧），持有 `volatile SemanticRouteClassifier current`，状态：`DISABLED / READY / DEGRADED`。
- 启动失败进入 `DEGRADED`，按退避（30s 起，上限 5min）后台探测；探测只做轻量 ping + 指纹校验，重建走单飞（AtomicBoolean）。
- 重建成功前旧实例继续服务；成功后原子替换并关闭旧实例；重建期间查询用旧索引/旧阈值（若存在），否则 fail-open 回 L2。
- 嵌入客户端接入现有 `EmbeddingCircuitBreaker`，只用于快速失败；恢复由生命周期探针负责，两者职责分离。
- 配置 `payroll.router.semantic.auto-recover`（默认 true）与 `probe-interval-ms`。
- **跨实例语义**（v0.3）：指纹索引名让「重建」天然幂等——同指纹并发写同一 `_id` 是覆盖而非冲突；不同指纹写不同索引，互不删除。因此生命周期不持有分布式锁，也不做跨实例协调；旧指纹索引的清理交给离线维护任务（§6.2）。
- 单实例内的重建仍用单飞（AtomicBoolean），避免同一进程重复灌数据；跨实例重复灌数据只消耗一次多余写入，不影响正确性。

### 9.3 验收

- 场景测试：启动时 Ollama 不可用 → DEGRADED 且决策回 L2；恢复后 ≤ 3 个探测周期回到 READY。
- 重建风暴测试：并发 50 次 classify 期间触发重建，查询全部成功（旧索引服务），重建只执行一次。
- 关闭 auto-recover 时行为回到一次性判定（作为回滚开关）。
- **滚动发布演练**（v0.3）：老实例（F1）持续服务，新实例（F2）启动；断言老实例检索走 F1 索引、新实例走 F2 索引、老实例 READY 状态不被新实例影响；下线老实例后 F1 索引仍存在，且不产生任何跨索引删除。

### 9.4 回滚

`auto-recover=false` + 重启，即回到当前一次性判定；状态机为新增组件，可整体移除。

---

## 10. S5：契约、配置治理与索引校验

### 10.1 改动清单

| 文件 | 改动 |
| --- | --- |
| `SemanticRouteSettings.java` | 非法值改为启动 fail-fast（抛 `IllegalArgumentException`），不再静默回退 0.50/0.05；缺省仅在配置项缺省时生效 |
| `SemanticRouteClassifier.java` | `Decision` 增加 `source`、`modelDigest`、`seedFingerprint`、`reasonCode`，保留 top2 摘要；仅增加合并点会消费或被快照落库的字段 |
| `RouteIntentStore.java` | 索引名模板 `payroll-route-intents-{dim}-{digest8}-{seed8}`（**S1 已引入指纹索引名**；本批只补启动 mapping 校验）；固定名覆盖仅用于单实例回滚，多实例禁用；启动读取已存在 mapping，dims 不符直接拒绝启用 |
| `chat_routing` 快照 | 增加语义来源字段与迁移说明；旧快照缺字段时读取端按空处理 |
| `docs/kb-routing-policy-spec.md` | §6.1 增加指向本规格的链接与「默认关闭 / 影子 → 灰度」说明 |

### 10.2 验收

- 配置用例：`min-score=1.5`、`margin="abc"` 等非法输入启动失败，错误信息含字段名与合法区间。
- `Decision` 序列化用例：快照字段齐全；旧快照反序列化不报错。
- 索引用例：mapping 维度与配置不一致时拒绝启用并给出原因码。

### 10.3 回滚

契约字段为增量；回滚到旧版本时新字段被忽略。fail-fast 可用 `payroll.router.semantic.enabled=false` 绕过。

---

## 11. 开量门槛与回滚（S6）

| 项 | 门槛 |
| --- | --- |
| 影子时长 | ≥ 2 周或 ≥ 5k 非薪酬轮次（与 §3 D2 一致） |
| 真实样本占比 | 校准集 `real` ≥ 30% |
| 可用性 | `unavailable` ≤ 0.5%，超时 ≤ 1% |
| 质量（按 §1.1 双门槛） | `kb_admin` precision ≥ 0.98；全局 precision ≥ 0.95；`kb_read` recall ≥ 0.90；`other` 误 veto ≤ 2% |
| 标注可信度 | 双人 κ ≥ 0.7；holdout 指标附 bootstrap CI（§8.2.1、§8.5） |
| 灰度 | 5% → 25% → 100%，每档观察 ≥ 3 天，指标不回退才进下一档 |
| 回滚 | `enabled=false` 即时生效；阈值文件保留上一版 |

被吞轮次（L0 薪酬一票否决导致制度问题未检索）单列指标，先量化再按 D3 决策，不并入本期阈值。

---

## 12. 风险

| 风险 | 缓解 |
| --- | --- |
| 真实样本不足，校准 CI 过宽 | 延长影子期；阈值文件标注置信区间，不达标不开量 |
| Ollama 同名 tag 换权重 | 模型 digest 进指纹与阈值绑定，启动校验 |
| ES collapse 与 script_score 组合行为差异 | 真实索引对拍用例；保留 `top-mode=full` 回滚 |
| 重建期间打爆 Ollama/ES | 单飞重建 + 退避 + 旧索引继续服务 |
| 影子记录引入 PII | 只存问题哈希、label、分数；原文不落库 |
| 双实例/蓝绿并存互删索引 | 索引按指纹隔离（§6.2）；不自动删除旧索引；清理任务留档 |
| 同指纹并发重建写冲突 | `_id` 用指纹派生，写入幂等；`count(fingerprint, model)` 收敛校验 |
| 回滚到固定索引名重新触发互删 | 固定名覆盖仅单实例可用；回滚前列出并排空其它实例（§6.5） |

---

## 13. 验收总表（DoD）

- [x] S0：四项指标上线（attempts/reason/latency/margin/unavailable/shadow-dropped）；影子模式决策等价性用例通过（`KbRoutePlanner.plan(..., shadow)` 单测：影子开关下语义结果被旁路，合并结果与未启用一致，`routing_json` 语义快照同时置空）；逐轮影子事件 schema 快照 + 采样率 ±2% 对拍通过
  - [ ] P95 延迟增量 < 10ms：未在真实 ES/Ollama 环境测量，留待影子期
- [x] S1：种子/label/模型 digest/维度变化均触发重建，且索引已存在时复用（`bootstrap` 幂等用例）；双指纹并存与同指纹并发重建（单飞）用例通过（`FakeIndex` 离线切片）
  - [ ] 真实 ES 上的双实例滚动发布演练未执行
- [x] S2：collapse 与全量 top 对拍一致（同向量同数据等价用例）
  - [ ] 900 条基准数据留档未做；当前校准集仅 60 条合成样本
- [ ] S3：holdout 指标达标并输出混淆矩阵与 CI；阈值文件绑定 digest；标注双人 κ ≥ 0.7 且 10% 复核无系统性偏差
  - 状态：阈值加载/绑定校验与 `@Tag("eval")` 校准测试已实现；**真实校准数据、κ 与阈值文件均未产出**，阈值文件按设计缺席，运行时继续使用全局 `min-score=0.50` + `margin=0.05`
- [ ] S4：停 Ollama / ES 各一次，恢复演练通过；滚动发布演练（F1/F2 并存无互删）通过
  - 状态：`SemanticRouteLifecycle` 状态机、退避探测、单飞重建已实现并通过离线用例；真实停服恢复演练未执行
- [x] S5：非法配置启动失败；索引 mapping 校验生效（代码路径）；固定名回滚路径标注单实例限制（§6.5/§12）；`ChatRouting` 快照兼容用例通过
  - [ ] 真实 ES 上的 mapping 维度不匹配启动失败未实测
- [x] 全量测试绿（1629/0/0/8，skipped 为环境门禁与 eval）；`kb-routing-policy-spec.md` 完成回写

---

## 14. 实施记录

**2026-11-28（S0–S5 代码落地，未提交）**

- 范围：S0 指标/日志/影子、S1 指纹与自举、S2 collapse 检索、S3 阈值文件与 eval 骨架、S4 生命周期自愈、S5 配置 fail-fast/索引校验/快照兼容。
- 新增：`RouteIntentIndex`（检索接缝）、`SemanticRouteMetrics`、`SemanticShadowRecorder`、`SemanticRouteLifecycle`、`SemanticThresholds`；新增测试 `SemanticRoutingRemediationTest`（18 项）、`SemanticThresholdEvalTest`（`eval` 门禁）。
- 关键行为：索引名 `payroll-route-intents-{dim}-{digest8}-{seed8}`，`_id=fp-i` 幂等写入，不做运行时删除；`top-mode` 默认 collapse；种子/label/模型 digest/维度变化触发重建一次；单飞 + 退避探测（30s 起、上限 5min）；影子模式经 `KbRoutePlanner.plan(..., shadow)` 强制旁路语义且不写 `routing_json` 语义快照；配置、阈值绑定与种子/阈值类失败直接 DISABLED，不再探测。
- 测试：全仓 `mvn -o -B test` 1629 通过 / 0 失败 / 0 错误 / 8 跳过；语义子集 25/25（`SemanticRouteClassifierTest` 7 + `SemanticRoutingRemediationTest` 18）。
- 偏差与未完成（不得视为达标）：
  1. 校准集仅 60 条合成样本（规格要求 200–300、`real` ≥ 30%），`SemanticThresholdEvalTest` 因数据量不足按 assumption 跳过；真实阈值文件未产出，继续使用全局阈值。
  2. 900 条 collapse 基准未生成；对拍仅在等价输入上验证。
  3. 影子期 2 周观测、双人 κ、10% 复核均未执行。
  4. 真实 ES/Ollama 停服恢复与双实例滚动发布演练未执行，生命周期与蓝绿隔离仅由离线用例覆盖。
  5. 固定索引名覆盖仅保留作单实例回滚路径，未做多实例互删演练。
- 开量结论：`enabled` 保持 false；上述 1–4 完成后才可按 §11 门槛评审。


---

## 附录：评审 8 条证据位

| 条目 | 证据 |
| --- | --- |
| 入口过滤 | `KbRoutePlanner.java:23-31`（仅 NONE/CANDIDATE_BOUND/FORCE_KEYWORD 调用语义）；`:38` 薪酬直接 NONE |
| 打分与坐标 | `RouteIntentStore.java:38`（cosine + 1.0）、`:199`（回读减 1.0） |
| 全量取回 | `RouteIntentStore.java:166-167`（limit = 种子总数） |
| 静默 clamp | `SemanticRouteSettings.java:23-24` |
| 一次性判定 | `SemanticRouteClassifier.java:34`（ready final）、`:43-49`（私有构造） |
| 无消查/无恢复 | `SemanticRouteClassifier.java:89-107`（两次 4 参构造，未接 breaker） |
| 版本人工维护 | `RouteIntentSeeds.java:15`（注释要求同步递增 version） |
| 模型 tag 可漂移 | `OllamaEmbeddingClient.java:157`（available 只比对 tag 名） |
