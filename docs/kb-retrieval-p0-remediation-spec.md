# 知识库检索 P0 整改规格 v0.2

- 状态：代码与测试已实施（D1–D4 按推荐项 A 执行；P0-A/B/C 已落地并随全量回归验证，见 §7.5 实施记录）。尚未完成：§7.3 实机验收（nginx 8880）、MySQL profile 启动验证、业务方签核
- 日期：2026-12-03（v0.2 同日修订）
- 修订：P0-1 向量分口径统一、P0-2 金标覆盖生产准入路径、P0-3 上线标准收窄；取消 `ScoredHit` 新增字段；时效增加乐观锁与时区；7.1 示例与测试名对齐实现
- 范围：`payroll-backend/kb`、`payroll-common`（引用与工具层）、`frontend/src/kb`、`payroll-tests`
- 读码基线：仓库 main + 未提交工作区（`KbRetrievalService`、`KbSkillService`、`KbDtos` 等有未提交改动）

## 1. 背景与目标

平台已经是完整的 RAG 骨架：解析/OCR、父子分块、三路召回（VECTOR/BM25/TITLE_PATH）、RRF 融合、引用溯源、库级权限都已具备。差距不在"有没有检索"，而在三件事：

1. **没有检索质量金标**：只有路由金标 150 条和 agent 路由 50 条，没有"问题→应命中文档→是否应拒答"的评测集，所有阈值、重排、嵌入替换都无法验收。
2. **排序与准入没有解耦**：阈值只作用于向量路，融合分按批次最大值归一，top1 恒为 1.0。弱相关但字面命中的制度段落会绕过阈值被当作依据。
3. **没有政策时效与真实版本**：`kb_document` 无生效/失效日期；引用里的 `document_version` 实际是分块配置版本 ID，审计无法回答"依据的是哪一版制度"。

本规格只治理这三项。目标是让"公司文档问答"在**可度量、可拒答、可追溯时效**三条上达到可上线标准。

### 1.1 北极星与护栏

| 指标 | 目标 | 口径 |
| --- | --- | --- |
| Recall@5 | ≥ 0.85 | 确定性金标，50 道可答题，micro 平均 |
| MRR@5 | ≥ 0.70 | 同上 |
| 拒答准确率 | ≥ 0.85 | 20 道应拒答题（17/20 正确拒答） |
| 过期制度误召回 | 0 / 10 | 10 道时效题，top5 不得出现失效版 |
| 引用版本正确率 | 100% | `document_version` 等于内容版本，非配置版本 |
| 检索 P95 耗时 | 增幅 ≤ 20% | 相对改动前基线，现场文档集 |

指标地板定义见附录 A；首次基线运行后可下调，但必须在 PR 说明理由，不允许静默降低。

### 1.2 不做什么

- 不做文档级/密级权限（P1，另立规格）。
- 不换 embedding 模型、不接真 rerank 模型（P1）。
- 不做 ES kNN、不改索引结构（P2）。
- 不做 LLM 微调。
- 不改现有 RRF 排序算法，只新增准入层。

## 2. 现状（读码证据）

| 编号 | 现状 | 证据 |
| --- | --- | --- |
| S1 | 阈值只传向量路；BM25/标题路用独立的 0.3 门槛 | `KbRetrievalService.java:166`、`:432`、`:682`、`:704`；`KbRetrievalSettings.java:44-45` |
| S2 | 融合分按本批最大值归一，top1 恒为 1.0 | `KbRetrievalService.java:1270` |
| S3 | 无准入层；空结果只来自"无就绪文档"或 ASCII 主题门禁 | `KbRetrievalService.java:392-409`、`:176-179` |
| S4 | 文档无生效/失效日期、无内容版本、无版本标签 | `V2__knowledge_base.sql:62-86`；`KbModels.java:83` |
| S5 | 引用 `document_version` 填的是 `configVersionId` | `KbRetrievalService.java:1089`；`KbSkillService.java:364` |
| S6 | 没有检索金标与指标测试 | `payroll-tests/src/test/resources/` 只有 `routing/`、`eval/`；KB 测试均为结构断言 |
| S7 | 管理台检索测试只传 query/topK/threshold；文档编辑只有名称/目录 | `KbDtos.java:269`；`DocumentsTab.vue:225` |

### 2.1 与既有文档的冲突（实现时必须同批修正）

- `rag-accuracy-remediation-spec.md` 的 F1 已部分修复（阈值现已生效于向量路），F2 已由 `RerankProvider` 抽象修复；规格描述过期。
- `citation-traceability-prd.md` 的 P0（正文 `[n]`、来源区、引用快照、低置信）已实现，现状章节过期。

## 3. 范围与分期

| 批次 | 内容 | 依赖 | 估时 |
| --- | --- | --- | --- |
| P0-A | 检索金标 + 指标测试 + 基线记录 | 无 | 2.5 人日 |
| P0-B | 准入层 + 拒答 + 分数语义 + 前端阈值/诊断 | P0-A（用金标校准） | 3.5 人日 |
| P0-C | 文档时效 + 内容版本 + 引用修正 + 前端编辑 | P0-A（时效题验证） | 3.5 人日 |

执行顺序固定：A → B；C 可在 A 之后并行。B 未完成前不改生产默认阈值。

## 4. 设计

### 4.1 P0-A：检索金标与评测闭环

#### 4.1.1 语料与用例

新增 `payroll-tests/src/test/resources/kb-eval/kb-eval-cases.json`，使用虚构的"示例公司"制度文本，禁止导入真实公司文档或员工数据。

固定规模：

| 组成 | 数量 | 说明 |
| --- | --- | --- |
| documents | 14 | 覆盖薪酬福利、考勤休假、报销差旅、人事制度、IT 安全五类；其中 2 组同制度新旧两版 |
| chunks | 104 | 每文档 6–12 块，含 `titlePath`、`pageNo`、`seq` |
| cases: answerable | 50 | 每类 10 题，含 10 道同义改写题 |
| cases: no_answer | 20 | 10 道主题完全不在语料；10 道"字面相似但主题错误"（专门打准入） |
| cases: stale_version | 10 | 问题只应命中现行版 |

固定 `asOf = "2026-12-01"`，所有用例在同一时间切片下评估。

编写约束：20 道 no_answer 中"字面相似"的 10 题，必须用 `LexicalTokens.terms` 实测覆盖率（内容 + 标题路径）低于准入地板 0.35，否则准入测试无效。中文按二元组切分，只有共享二元组才算重合（例如"年假工资"与"病假工资"共享"假工/工资"）。

JSON 结构（字段名固定，实现不得改名）：

```json
{
  "version": "2026-12-03.2",
  "asOf": "2026-12-01",
  "documents": [
    {
      "id": 1,
      "name": "差旅报销管理办法（2026版）",
      "effectiveFrom": "2026-01-01",
      "effectiveTo": null,
      "versionLabel": "2026版",
      "contentVersion": 2
    }
  ],
  "chunks": [
    {
      "id": 101,
      "documentId": 1,
      "seq": 3,
      "content": "市内交通费凭票报销，单次不超过 100 元。",
      "titlePath": "第二章/交通费",
      "pageNo": 4
    }
  ],
  "cases": [
    {
      "id": "kb-eval-001",
      "category": "expense",
      "query": "市内交通费一次最多报多少",
      "expect": { "chunkIds": [101], "abstain": false }
    },
    {
      "id": "kb-eval-051",
      "category": "no_answer",
      "query": "公司班车几点发车",
      "expect": { "abstain": true }
    }
  ]
}
```

#### 4.1.2 确定性边界（必须写进测试注释）

P0-A 的确定性评测**不覆盖向量语义**：测试用零向量 stub，召回只走 BM25 + TITLE_PATH，因此能稳定评估词法召回、准入门槛、时效过滤和拒答，不依赖 Ollama/ES。向量语义质量由 P1 的实机评测（`scripts/kb-retrieval-live-eval.mjs`，本规格不实现）负责。

#### 4.1.3 指标定义

对 top5 命中集合 `H` 与金标集合 `G`：

- `Recall@5 = Σ|H∩G| / Σ|G|`，仅 answerable 题。
- `Hit@5 = |{题: H∩G≠∅}| / 50`。
- `MRR@5 = mean(1 / rank(first correct))`，无命中记 0。
- `AbstainAccuracy = 正确拒答数 / 20`；"正确拒答"为 `hits` 为空。
- `StaleLeak@5` = top5 出现失效版 chunk 的题数，目标 0/10。

#### 4.1.4 测试类

新增 `payroll-tests/src/test/java/io/agentscope/examples/payroll/kb/KbRetrievalEvalTest.java`：

- 复用 `KbRetrievalFusionTest` 的假 store 装配方式（`KbChunkStore`/`KbDocumentStore`/`KbConfigService` 匿名子类），不修改生产代码。
- 测试级设置 `KbRetrievalSettings`：`recall-routes=VECTOR,BM25,TITLE_PATH`，零向量使 VECTOR 路不产生有效命中；`maxPerDocument=10`，避免限流影响 Recall；准入 `100% 打开`（threshold=0.35），金标必须覆盖生产实际生效的过滤路径。
- 四个测试：
  1. `caseSetMatchesSpec`：14/104/50/20/10 与分类计数。
  2. `metricsMeetFloors`：输出指标表并断言附录 B 地板。
  3. `staleVersionNeverLeaks`：过期版不得进入 top5（P0-C 完成后才可能通过）。
  4. `noAnswerAbstains`：20 道 no_answer 全部 `hits` 为空（P0-B 完成后才可能通过）。
- 指标表通过 `System.out` 打印，便于 CI 日志对比；不引入新依赖。
- 基线已写入 `docs/kb-retrieval-baseline.md`（语料 SHA-256、配置快照、指标与日期）。语料或用例变更即视为基线变更，必须同批更新该文件。
- 向量分语义由 `KbVectorScoreTest` 单独锁定（ES 脚本保留原始余弦、`normalizedVectorScore` 截断到 `[0,1]`），与本金标解耦。

### 4.2 P0-B：准入层与分数语义

#### 4.2.1 两个阈值，语义分开

| 配置 | 含义 | 作用点 | 默认 |
| --- | --- | --- | --- |
| `similarityThreshold` | 向量召回门槛（保留原名） | `vectorRoute` 内 | 0.30 |
| `admissionThreshold` | 绝对相关性准入门槛（新增） | 融合与重排之后 | 0.35 |

`similarityThreshold` 不再承担"答不答"的职责；前端文案从"相似度阈值"改为"向量召回阈值"。融合分仍保留用于排序与展示，但它是按批归一的分（top1 恒为 1.0），不得作为准入依据；诊断字段 `relevance` 单列绝对相关性。

**P0-1（v0.2 修订）**：整改前 ES 向量打分是 `(1+cos)/2`，本地路径是 `max(0,cos)`，同一 `admissionThreshold` 在两条路径上含义不同。本次统一为原始余弦：

- ES `script_score` 固定为 `cosineSimilarity(params.q, 'vector')`（常量 `VECTOR_SCORE_SCRIPT`）；
- 响应解析统一走 `normalizedVectorScore(cosine) = clamp01(cosine)`，与本地 `Math.max(0, cosine)` 对齐；
- `KbVectorScoreTest` 断言脚本保留原始余弦、且截断函数在负值/越界处的行为。

#### 4.2.2 绝对相关性 `relevance`

在融合完成、正文回表之后，对每条 `ScoredHit` 计算：

```
tokens     = 去重后的 LexicalTokens.terms(query)
coverage   = |tokens ∩ LexicalTokens.terms(titlePath + "\n" + content)| / |tokens|
relevance  = clamp01(max(vectorScore, coverage))
```

- `vectorScore` 是向量路的余弦分（已有，未按批归一）。
- `coverage` 是绝对词法覆盖率，解决 BM25 分按批归一无绝对语义的问题。
- `tokens` 为空时 `relevance = vectorScore`。
- 只对融合后候选（≤ 40 条）计算，禁止对全量候选计算。

**v0.2 修订**：不再给 `ScoredHit` 增加字段。`relevance` 在重排之后由 `relevance(hits, query)` 一次性计算为 `Map<chunkId, Double>`，与 `citations()` 一起消费：

- 重排只改顺序，不参与 `relevance` 计算，也不回写；
- 省去 `toScoredHit`、`rerank` 两处重建的字段透传，避免未来漏传；
- 准入过滤后仍按原顺序取 topK。

#### 4.2.3 流水线

```
融合 → 正文回表 → 重排（只改顺序） → 计算 relevance → 准入过滤 → topK → 引用
```

`relevance` 只依赖 `query` 与每条命中自身的 `vectorScore/titlePath/content`，因此放在重排前后计算等价；实现放在重排之后，便于复用最终候选集。

准入条件：`relevance >= admissionThreshold`。被过滤的命中不进入引用、不进入工具结果。

#### 4.2.4 配置与开关

`KbConfigModels.RetrievalConfig` 新增：

```java
public boolean admissionEnabled = true;
public double admissionThreshold = 0.35;
```

- 配置 JSON 向后兼容：旧版本缺少字段时使用字段初始值（Jackson 对 public 字段 POJO 只覆写出现的字段）。
- `KbConfigService` 校验 `admissionThreshold ∈ [0,1]`，与 `similarityThreshold` 同一段校验。
- v0.2：删除从未被读取的 `noAnswerStrategy`（前后端同批移除；Spring 的 `ObjectMapper` 忽略存储 JSON 中的旧键，旧配置无需迁移）。
- `KbRetrievalSettings` 新增服务级总开关 `payroll.kb.retrieval.admission-enabled`（默认 `true`），构造参数追加在末尾。优先级：服务级关 → 跳过；库配置 `admissionEnabled=false` → 跳过。

#### 4.2.5 请求、响应与诊断

- `RetrievalTestRequest` 追加 `Double admissionThreshold, LocalDate asOf`，保留现有 4 参构造器（`KbSkillService.java:481`、两个测试不受影响）。
- `admissionThreshold` 仅管理台检索测试可覆盖，聊天链路只读库配置。
- `RetrievalHit` 追加 `double relevance` 与 `String versionLabel`（4.3.5），旧构造器补默认值。
- `RetrievalResult.diagnostics` 新增键：
  - `asOf`：`YYYY-MM-DD`
  - `admission`：`{enabled, threshold, dropped, reason}`
  - `abstained`：`true|false`；弃答时 `reason=LOW_RELEVANCE`
- 每条命中新增 `relevance` 字段，供管理台核对。

#### 4.2.6 拒答链路

- 准入后为空：`hits=[]`、`abstained=true`、`answer=null`，不调用 `KbAnswerService`。
- `KbSkillService` 工具响应新增 `abstained`（布尔）；用户可见文案沿用现有"当前知识库未收录该内容，请检查文档是否处理完成或换关键词"（`KbQueryTools.java:172`），本规格不改提示词。
- 聊天引用、前端来源区无需改动：无命中即无引用。

#### 4.2.7 前端（检索测试页）

`frontend/src/kb/views/detail/RetrievalTab.vue`：

- "相似度阈值"改为"向量召回阈值"。
- 新增"准入阈值"数字输入（0–1，步长 0.01），初始值取 `config.retrieval.admissionThreshold ?? 0.35`。
- 请求体追加 `admissionThreshold`（`frontend/src/kb/api/index.js:305`）。
- 结果区新增：弃答横幅（显示 `reason`）、每条命中显示 `relevance`；诊断区展示 `asOf` 与 `admission`。

### 4.3 P0-C：文档时效与真实版本

#### 4.3.1 迁移

新增 `payroll-common/src/main/resources/db/migration/common/V31__kb_document_effectivity.sql`（以当时最新版本号顺延）：

```sql
ALTER TABLE kb_document ADD COLUMN effective_from DATE NULL;
ALTER TABLE kb_document ADD COLUMN effective_to DATE NULL;
ALTER TABLE kb_document ADD COLUMN version_label VARCHAR(64) NULL;
ALTER TABLE kb_document ADD COLUMN content_version BIGINT NOT NULL DEFAULT 1;
```

- `DATE` 为 H2（MODE=MySQL）与 MySQL 共同支持的类型，日期粒度符合制度语义，避免时区换算。
- 不新增索引：过滤发生在 `readyDocuments` 返回的内存集合上，单库文档量为百级；P1 若单库超 5000 文档再加 `(series_id, status, effective_from, effective_to)`。
- 历史行自动获得 `content_version=1`，两个日期为空表示"永久有效"，与现有行为一致。

#### 4.3.2 领域与存储

- `KbModels.Document` 末尾追加 `LocalDate effectiveFrom, LocalDate effectiveTo, String versionLabel, long contentVersion`。
- `KbDocumentStore.SELECT`（`:23-27`）追加四列；`map()`（`:409`）读取；`insert()` 写入。
- 构造点全部更新（共 4 处）：`KbDocumentService.java:166`、`KbDocumentStore.java:409`、`KbRetrievalFusionTest.java:669`、`KbTaskRecoveryTest.java:246`。
- 新增 `updateEffectivity(long documentId, LocalDate from, LocalDate to, String versionLabel, long expectedRowVersion)`，SQL 带 `AND row_version = ?` 并 `row_version = row_version + 1`；返回 `false` 表示并发冲突。
  服务层用 `request.rowVersion()`（缺省取当前值）做期望版本，冲突抛 `PayrollConflictException`，由统一处理器映射为 HTTP 409 并带当前 `rowVersion`（v0.2 补充，review P1）。
- `updateResult(...)` 追加参数 `long newContentVersion`。调用方 `KbIngestService.java:205` 计算：
  `document.contentVersion() + (document.chunkCount() > 0 ? 1 : 0)`。
  语义：首次入库为 1；每次成功重解析 +1；失败/取消不增加。
- `rowVersion` 语义不变，仅用于元数据并发控制。

#### 4.3.3 接口

- `DocumentView`（`KbDtos.java:165`）追加 `effectiveFrom, effectiveTo, versionLabel, contentVersion`。
- 新增接口：

```
PUT /api/kb/series/{seriesId}/documents/{documentId}/effectivity
Body: { "effectiveFrom": "2026-01-01", "effectiveTo": null, "versionLabel": "2026版", "rowVersion": 3 }
```

`rowVersion` 可选；不传时按“读取后立即写入”处理，传了则做乐观锁校验（v0.2 补充）。

- 语义为**全量替换**：字段为 `null` 即清空。这样可以区分"不改"与"清空"，避免 PATCH 记录在 Jackson 下无法区分缺失与 null。
- 校验：两个日期都存在时 `from <= to`；`versionLabel` ≤ 64 字符；`effectiveFrom/To` 为 ISO 日期。
- 权限沿用 `permissionService.requireMaintain`（EDITOR 及以上）；审计事件 `kb.document.effectivity`，目标 `kb_document`，记录修改前后值。
- 现有 `PATCH /documents/{id}` 仍只负责名称与目录，不扩展到时效字段。

#### 4.3.4 检索过滤

- `readyDocuments(long seriesId)` 改为 `readyDocuments(long seriesId, LocalDate asOf)`（`:1095`，调用点 `:176`）。
- 有效条件：`(from == null || !from.isAfter(asOf)) && (to == null || !asOf.isAfter(to))`；即生效日当天生效、失效日当天仍有效。
- `asOf` 来源：`request.asOf()`，为空时 `LocalDate.now(ZoneId.of("Asia/Shanghai"))`（v0.2 明确业务时区，避免服务器 UTC 导致日期提前一天）。聊天链路恒为今天；管理台检索测试可指定日期做回溯核查。
- ES 不需要改 mapping、不需要重建索引：ES 召回结果最终都要经过 `byId` 与 `valid(chunk, readyDocuments)` 过滤，过期文档会在这一层被丢弃。代价是 `script_score` 仍会扫描过期文档，属 P2 性能问题，语义正确。
- 融合路径与 legacy 路径使用同一份 `readyDocuments`，行为一致。

#### 4.3.5 引用与展示

- `RetrievalHit.documentVersion` 改为 `document.contentVersion()`（替换 `KbRetrievalService.java:1089` 的 `configVersionId()`）；追加 `String versionLabel`。
- `Citation` 末尾追加 `String versionLabel`；两个现有构造器都补默认空串；6 处构造点更新：
  `KbCitationCollector.java:99`、`KbContextPacket.java:196` 及 4 个测试。
- `KbCitationCollector` 读取工具响应中的 `version_label`，写入快照；`KbSkillService` 的 payload 追加 `version_label`（`:364` 附近）。
- 聊天来源卡展示 `版本 {versionLabel}`；为空时展示 `内容版本 {documentVersion}`。历史引用不回填，显示"版本未知"。
- 引用 JSON 仍随消息落库，新增字段向后兼容；旧消息反序列化时 `versionLabel` 为空。

#### 4.3.6 前端（文档页）

`frontend/src/kb/views/detail/DocumentsTab.vue`：

- 编辑弹窗（`:225`）增加"版本标签"输入与"生效日期/失效日期"日期选择器（`value-format="YYYY-MM-DD"`），前端校验 `from <= to`。
- 保存逻辑：名称/目录走原 PATCH；时效字段走新 `PUT .../effectivity`。两个请求任一失败，提示具体失败项，不做静默部分成功。
- 列表行增加版本/生效期展示（紧凑文案：`2026版 · 2026-01-01 起`；无日期显示"长期有效"）。
- `documentApi` 新增 `updateEffectivity(seriesId, id, data)`；`mapDocument`（`api/index.js:39`）无需改动（字段原样透传）。

### 4.4 权限与审计

- 读取：不变，`@RequirePermission(Permissions.KB_READ)` + `requireRead`。
- 时效修改：`requireMaintain`（EDITOR/ADMIN/OWNER），新增审计事件。
- 不新增权限码，不改权限模型。

### 4.5 兼容性

| 面 | 兼容策略 |
| --- | --- |
| 库配置 JSON | 新字段缺失时取默认值；旧配置版本无需迁移 |
| `/retrieval/test` 请求 | 新字段可选；旧客户端行为不变 |
| 检索响应/工具 payload | 只增字段；`document_version` 语义修正，但字段类型不变 |
| 引用落库 | 只增字段；旧消息空值可读 |
| 迁移 | 只加可空列与带默认值的列；回滚应用即可，数据无需清理 |

### 4.6 改动影响面（编译级清单）

| 实体 | 改动 | 必须同步的构造/调用点 |
| --- | --- | --- |
| `KbModels.Document` | +4 字段 | 4 处构造、SELECT、map |
| `KbDtos.DocumentView` | +4 字段 | `KbDocumentService.view()` |
| `KbDtos.RetrievalHit` | +2 字段 | `KbRetrievalService.citations()`、旧构造器、前端映射 |
| `KbDtos.RetrievalTestRequest` | +2 字段 | 保留 4 参构造器，既有 3 处调用不改 |
| `Citation` | +1 字段 | 6 处构造、2 个构造器 |
| `ScoredHit`（私有） | 不改 | v0.2：`relevance` 用旁路 `Map<Long, Double>` |
| `KbElasticsearchService` | 向量分口径 | `VECTOR_SCORE_SCRIPT` 常量 + `normalizedVectorScore` |
| `KbDtos.DocumentView` | +`rowVersion` | 时效编辑回传乐观锁版本 |
| `KbRetrievalSettings` | +1 参数 | `KbRetrievalFusionTest` 三处 `new KbRetrievalSettings`（`settings`、`esSettings`、legacy 用例内联） |
| `updateResult` | +1 参数 | `KbIngestService` 1 处 |

## 5. 决策点

### D1 金标规模与语料来源

| 方案 | 内容 | 优点 | 缺点 |
| --- | --- | --- | --- |
| A（推荐） | 14 篇虚构制度 + 80 题（50/20/10） | 无敏感数据、可版本化、当天可写 | 与真实文档分布有偏差 |
| B | 100 题真实脱敏文档 | 分布真实 | 脱敏成本高、更新不可控 |
| C | 60 题最小集 | 最快 | no_answer 仅 10 条，单条 10pp，统计无意义 |

推荐 A。理由：当前缺的是"可复现的闸门"，不是"最真实的基准"；真实分布放到 P1 的实机评测补齐。

### D2 准入算法

| 方案 | 内容 | 优点 | 缺点 |
| --- | --- | --- | --- |
| A（推荐） | `relevance = max(向量余弦, 词法覆盖率)`，阈值按库配置 | 绝对语义、零外部依赖、可解释 | 同义改写依赖覆盖率，可能偏严 |
| B | 用 rerank 模型分作准入 | 语义更准 | 依赖真 Cross-Encoder，当前只有启发式，无法落地 |
| C | 融合分相对 top1 比例截断 | 改动小 | 批次相关，样板库仍可能整体高分 |

推荐 A。B 留到 P1 真 rerank 就绪后，用金标对比再切换。

### D3 时效与版本模型

| 方案 | 内容 | 优点 | 缺点 |
| --- | --- | --- | --- |
| A（推荐） | 文档级 `effective_from/to + version_label + content_version`，接受新旧版并存 | 改动小、语义清晰、可回溯 | 依赖管理员维护失效日期 |
| B | 引入 `supersedes` 血缘 + 强制单一现行版 | 自动切换、无重叠 | 需要文档族模型与迁移，P0 过重 |
| C | 分块级时效 | 最细粒度 | 分块继承与维护成本高，无场景支撑 |

推荐 A。P0 允许同库新旧版并存，靠日期过滤；管理台对"同目录同名且生效期重叠"给出保存警告（不阻断），P1 再做文档族与自动失效。

### D4 上线与回滚

| 方案 | 内容 | 优点 | 缺点 |
| --- | --- | --- | --- |
| A（推荐） | 服务级总开关 + 库级开关，双默认开启 | 出问题可全局秒关，也可单库灰度 | 两个开关需运维理解 |
| B | 仅库级开关 | 简单 | 误伤时需逐库关闭 |
| C | 无开关 | 最少代码 | 不可回滚 |

推荐 A。上线顺序：先开管理台检索测试观察诊断，再开聊天链路；弃答率异常时先关服务级开关。

## 6. 实施任务

### 批次 A（P0-A）

1. 编写 `kb-eval-cases.json`（14 篇/104 块/80 题，含 2 组新旧版）。
2. 新增 `KbRetrievalEvalTest`，实现指标与四个测试。
3. 跑基线，写 `docs/kb-retrieval-baseline.md`，回填附录 B。
4. 更新 `docs/rag-accuracy-remediation-spec.md` 的 F1/F2/F7 状态。

验收：`caseSetMatchesSpec` 通过；基线文档落库；指标表可在 CI 日志复现。

### 批次 B（P0-B）

1. `RetrievalConfig` 加字段与校验；`KbRetrievalSettings` 加总开关。
2. `ScoredHit`/`RetrievalHit`/`RetrievalTestRequest` 扩字段；实现 `relevance` 与准入过滤。
3. 诊断键与工具 payload（`abstained`）落地。
4. `KbSkillService` 读取 `admission_threshold`。
5. 前端检索测试页改文案、加准入阈值、展示 relevance/弃答。
6. 测试：新增 `KbRetrievalAdmissionTest`（见 7.1），并让金标 `noAnswerAbstains` 通过。
7. 校准阈值，回写附录 B 与基线文档。

验收：金标 5 项指标达标；禁用总开关后行为与改动前一致。

### 批次 C（P0-C）

1. V31 迁移 + `Document`/store/service/DTO 扩展。
2. `PUT effectivity` 接口 + 审计 + 权限测试。
3. 检索 `asOf` 过滤（融合与 legacy 两条路径）。
4. 内容版本自增与引用修正（后端 + 工具 payload + 前端来源卡）。
5. 文档编辑弹窗与列表展示。
6. 测试：`KbDocumentEffectivityTest`（检索过滤用假 store；迁移与读写在 `PayrollDatabase.inMemory` 上跑真实 `KbDocumentStore`，复用 `H2ChatTraceStoreTest` 的建库方式，Flyway 会自动执行 V31）、金标 `staleVersionNeverLeaks` 通过。

验收：金标时效 10 题 0 泄漏；引用版本与内容版本一致；旧消息可正常渲染。

## 7. 验证

### 7.1 今天就会失败（整改前）

| 用例 | 输入 | 整改前的行为 | 期望 |
| --- | --- | --- | --- |
| `KbRetrievalEvalTest.metricsMeetFloors` | 金标 80 题 | 用例文件不存在，直接失败 | 指标达标 |
| `KbRetrievalAdmissionTest.lowCoverageHitIsRejectedAtDefaultThreshold` | 语料只有"员工可申请补充医疗保险。"，问"年假怎么申请" | BM25 因共享二元组"申请"命中并返回（v0.1 误写的"年假工资/病假工资"实测覆盖率 0.40 > 0.35，不能用作反例） | 弃答，`reason=LOW_RELEVANCE`（coverage=0.25 < 0.35） |
| `KbRetrievalAdmissionTest.bm25HitAdmittedWithoutVectorScore` | 向量召回阈值 0.99，BM25 满覆盖命中 | 只看向量阈值时命中会被误杀或误放 | 由准入层（覆盖率）决定答/拒，向量阈值不参与 |
| `KbVectorScoreTest.esScriptKeepsRawCosine` | ES 向量分 | `(1+cos)/2`，同一阈值在 ES/本地含义不同 | 原始余弦 + `clamp01`，两条路径一致 |
| `KbDocumentEffectivityTest.retrievalFiltersExpiredDocumentsAndReportsVersion` | 同一制度 2025 版（已失效）+ 2026 版 | 两版都返回 | 只返回 2026 版，引用带 `documentVersion=2` 与 `versionLabel=2026版` |
| `KbDocumentEffectivityTest.serviceThrowsConflictOnStaleRowVersion` | 用过期的 `rowVersion` 更新时效 | 后写覆盖先写 | `PayrollConflictException` → HTTP 409 |

### 7.2 命令

```bash
# 编译
mvn -o -q -DskipTests package

# 定向
mvn -o -pl payroll-tests -am test \
  -Dtest=KbRetrievalEvalTest,KbRetrievalAdmissionTest,KbDocumentEffectivityTest,KbRetrievalFusionTest \
  -Dsurefire.failIfNoSpecifiedTests=false

# 全量（涉及 common/protocol 契约时必跑）
mvn -o test

# 前端
cd frontend && npm run build && npm run test
```

### 7.3 实机验收（Run 模式）

1. 管理台 → 知识库 → 文档：上传两版制度（2025 版设失效日期为昨天，2026 版长期有效）。
2. 检索测试页：提问只有旧版才含的内容，断言返回空并显示弃答原因；提问新版内容，断言只命中新版且来源显示版本标签。
3. 聊天：同一问题，回答正文 `[n]` 与来源卡版本一致；无依据时回答"未收录"。
4. 关闭 `payroll.kb.retrieval.admission-enabled` 重启，重复第 2 步，行为退回改动前（用于回滚演练）。

### 7.4 DoD

1. `mvn -o -q -DskipTests package` 通过。
2. 定向测试与全量测试通过；金标测试进入常规执行。
3. 前端 `build` 与单测通过，nginx 8880 走通 7.3 全流程。
4. 迁移在 H2 与 MySQL 两种 profile 下均启动成功。
5. 诊断字段在检索测试页可见；审计记录可查。
6. 规格与代码冲突的旧文档已同批修正。
7. 基线文档 `docs/kb-retrieval-baseline.md` 固定语料 SHA-256、配置快照与实测指标；改动检索链路需先跑基线。
8. 向量分口径有独立单测；该测试在脚本退回 `(1+cos)/2` 时失败。
9. 文档编辑弹窗两个请求（PATCH 元数据 / PUT 时效）任一失败都提示具体失败项，不静默半成功。

### 7.5 实施记录（v0.2）

- P0-A：`KbRetrievalEvalTest` 4 个用例通过，实测 Recall@5=1.000、Hit@5=1.000、MRR@5=1.000、弃答 20/20、失效泄漏 0；基线 SHA-256 `c8b77cac…0b040`。
- P0-B：`KbRetrievalAdmissionTest` 5 个用例、`KbVectorScoreTest` 2 个用例通过；ES 与本地统一为原始余弦。
- P0-C：`KbDocumentEffectivityTest` 4 个用例通过（V31 随 `PayrollDatabase.inMemory` 自动迁移）；前端文档页、检索测试页、库设置与聊天来源卡已接入。
- 与 v0.1 的偏差：`relevance` 改用旁路 Map（不加 `ScoredHit` 字段）；`noAnswerStrategy` 前后端删除；`updateEffectivity` 增加 `rowVersion` 乐观锁；`asOf` 固定 `Asia/Shanghai`。
- 全量回归：`mvn -o test` 1769 用例，0 失败 / 0 错误 / 10 跳过。V31 带来的两处迁移断言已同步修正：`SchemaMigrationTest` 历史计数 30→31 并断言四个新列；`MigrationRecoveryTest` 的半成品恢复场景改为连同 V31 一起回退并从 `kb_document` 清理四个新列。

## 8. 风险

| 风险 | 影响 | 缓解 |
| --- | --- | --- |
| 准入阈值过严，正常提问被拒 | 可用性下降 | 金标校准；服务级开关秒关；诊断暴露 dropped 数量 |
| 覆盖率对同义改写不友好 | 召回下降 | 初始阈值 0.35 偏松；P1 引入同义词表/真 rerank |
| 管理员漏填失效日期 | 旧版继续被召回 | 保存时对同名同目录重叠日期告警；P1 血缘自动失效 |
| 历史引用无版本标签 | 审计信息缺口 | 明示"版本未知"，不回填；新引用完整 |
| 迁移在 MySQL 与 H2 行为差异 | 启动失败 | DATE 与可空列均为两方言公共子集；上线前双 profile 启动验证 |
| 覆盖率计算带来延迟 | P95 上升 | 仅对融合后 ≤40 条计算；实测增幅 >20% 时改为只对 topN 候选计算 |
| 过期文档占用 ES 向量 topN 名额 | 现行版召回变少（语义正确但召回下降） | P0 金标是词法路径，测不到；上线前用实机检索测试对比开关前后命中；P1 把日期过滤下推到 ES 查询 |

## 9. 验证结论（v0.2 已关闭）

1. H2（MODE=MySQL）对四个 `ALTER TABLE ... ADD COLUMN` 已实测：`KbDocumentEffectivityTest` 的 `PayrollDatabase.inMemory` 启动即执行 V31，建库与读写正常。MySQL profile 启动验证仍按 7.4-4 在部署前执行。
2. Jackson 对 public 字段 POJO 的新增字段：旧配置 JSON 缺省时使用字段初始值；`noAnswerStrategy` 的移除依赖 Spring 注入的 `ObjectMapper` 忽略未知键（Boot 默认关闭 `FAIL_ON_UNKNOWN_PROPERTIES`）。库内旧配置不需要迁移。
3. `KbAnswerService` 只在 `citations` 非空时调用；`relevance` 准入过滤在 `citations()` 之前完成，弃答时不触发生成。

## 附录 A：金标指标地板（初版，基线后可下调）

| 指标 | 地板 | 2026-12-03 实测 |
| --- | --- | --- |
| Recall@5 | 0.85 | 1.000 |
| Hit@5 | 0.95 | 1.000 |
| MRR@5 | 0.70 | 1.000 |
| AbstainAccuracy | 0.85 | 1.000 |
| StaleLeak@5 | 0 | 0 |

合成语料只有 80 题，指标接近满分说明链路行为正确，不代表真实分布召回率；真实脱敏金标仍按 D1 在 P1 建立。

任何下调必须在 PR 描述中给出基线与原因，并同步更新本附录。

## 附录 B：文档回写清单

| 文档 | 需要修改的内容 |
| --- | --- |
| `docs/rag-accuracy-remediation-spec.md` | F1 标为"部分修复"、F2 标为"已修复"、F5/F7 指向本规格 |
| `docs/citation-traceability-prd.md` | 现状章节标注 P0 已实现；补充 `version_label` |
| `docs/kb-rerank-provider-plan.md` | 注明默认仍为 heuristic |
| `AGENTS.md`（根） | 无需改；实现遵循现有 DB/接口约定 |
