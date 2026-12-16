# 知识库 FAQ 高置信直出与 ES 索引补偿方案（规格）

- 状态：**v0.2（2026-12-16）；批次 1（ES 索引补偿 P0-B1…P0-B5）已实施，批次 2（FAQ P0-A0…P0-A5）已实施交付、`payroll.kb.faq.mode` 保持 `off`，A0 owner 签字与种子内容确认仍待确认（切 `shadow`/`on` 前必须完成）**
- 日期：2026-12-16
- 关联：`docs/kb-chat-integration-design.md`、`docs/kb-task-recovery.md`、`docs/kb-retrieval-p0-remediation-spec.md`、`docs/kb-routing-policy-spec.md`
- v0.2 修订摘要（按 PM/P7 评审回写，映射见第八节）：补齐 FAQ 原始问题输入契约 `KbSearchOrigin`；FAQ 问题/别名收拢为单表唯一键并对齐 2000 字符引用快照；明确 `KbIndexStateTx` 同事务登记与 `TransactionRegistry`/`TransactionWhitelistTest`/`MappedStatementVerifier` 约束；ES 补偿补齐行租约令牌、`syncNow` 共享租约、`revision` CAS、ES 外部版本围栏与类型化异常；新增 `failure_type`/毒丸策略、`index_uuid` 重建识别、`kb_es_sync` 对账粒度与游标限流、全局总览与告警；新增 D9 分批交付与 A0 产品门禁、D10 残余窗口承诺口径；修正"MySQL-only / H2 已退役"等环境口径与代码证据行号。
- 硬约束：
  - **薪酬核算链路、工具集、路由、写确认行为一行不变**；FAQ 只作用于知识库检索通道 `kb_search`，不参与薪酬路由与计算。
  - 权限口径不变：先按库级 `READER` 解析可读库，再在可读库范围内匹配 FAQ；不可读库不得出现在命中或诊断信息中。
  - **MySQL 是唯一真值，ES 是派生索引**。承诺口径按 D10：不得出现"文档已 READY 但检索静默漏掉且无降级"——未同步期间该库强制走本地降级并暴露原因；外部删除在 ES 故障时允许存在有限残余窗口（≤对账周期 + 清理时间），不以"绝对零窗口"作为验收承诺。
  - `kb_search` 响应包络、聊天引用快照、历史消息兼容，不破坏旧数据读取。
  - 运行时**仅 MySQL**（H2 已退役），集成测试须走 `./scripts/test-db-up.sh --env` 提供的 MySQL；新 DDL 只放在 `payroll-common/src/main/resources/db/migration/common/`：批次 1（ES 补偿）使用 `V35__kb_es_sync.sql`，批次 2（FAQ）使用 `V36__kb_faq.sql`（已落盘未被其他迁移占用）。
  - 事务与持久层硬约束：涉及多语句写入的服务必须 `@Transactional` 并在 `TransactionRegistry`（`payroll-tests/.../db/support/TransactionRegistry.java`）登记、通过 `TransactionWhitelistTest`；SQL 只写在 MyBatis XML，新增语句必须同步 `MappedStatementVerifier.EXPECTED_STATEMENTS`（`payroll-common/.../db/support/MappedStatementVerifier.java:52`）并通过 `MapperXmlParseTest`；ES 等外部调用不得放进 DB 事务。
  - 新开关默认保守（FAQ 默认 `off`，ES 异步入库初始默认 `false`）。

## 一、结论与范围

两条工作线同批设计、**分批交付（D9）**：

1. **FAQ 高置信直出层**（批次 2，依赖 A0 内容门禁）：在知识库检索入口、查询嵌入之前增加 `FAQ-first` 匹配，且匹配输入是**用户原始问题**而非模型改写后的 query。命中已发布 FAQ 的高置信答案时，直接以现有 `kb_search` 结果结构返回，跳过 `embedQuery → 多路召回 → RRF → rerank`；未命中、低置信、跨库歧义、已过时效、原始问题缺失/过长或 FAQ 层异常时**保持原 RAG 链路**。答案由运营在知识库后台维护（带启停、别名、生效日期、乐观锁与审计），先 `shadow` 后 `on`。
2. **ES 索引补偿闭环**（批次 1，先交付）：用按 `(series_id, document_id)` 收敛的状态表 `kb_es_sync` 记录期望状态、`revision`、重试/失败类型与租约令牌；所有改变可检索状态的写路径与 DB 状态同事务登记；ES 写入/删除使用严格方法与类型化异常，并以外部版本号防止乱序覆盖；后台 worker 按行租约幂等重试；未同步期间检索按护栏走本地降级；定时对账 + 手动对账发现并修复漏索引、残留索引与重建后漂移。

明确不做（本阶段）：

- 不做 FAQ 端到端跳过模型直接回消息（D1 仅选 A 检索层直出）；P0 的"直出"指检索层直出，最终文本仍由 Agent 按工具结果生成并附带引用。
- 不做 FAQ 向量/语义匹配、FAQ 导入导出、低置信/未命中问题池（D8 另立项）。
- 不做 ES 分片/索引重建重构、不按分块存补偿 payload、不引入消息队列。
- 不改知识库详情「检索测试」页默认链路（P0 该页仍走 `KbRetrievalService.search`，不叠加 FAQ）。

## 二、待拍板决策（附推荐默认值）

| 编号 | 决策点 | 推荐方案 | 备选/影响 |
| --- | --- | --- | --- |
| D1 | "直出"边界与输入口径 | **A. 检索层直出，输入取用户原始问题**：每轮在会话上下文写入 `KbSearchOrigin`，`kb_search` 内部透传 `original_query`（截断 501 字符作过长哨兵，规范化后 >500 字跳过 FAQ）；无原始问题上下文时回落 `query` 并标记 `match_source=QUERY_FALLBACK`；FAQ 命中作为 `kb_search` 结果返回，保留 Agent 生成、引用、流式与审计 | B. 绕过模型直接返回 FAQ 原文（改 runtime/会话协议，P2 再评估）；若只用模型改写后的 query 匹配，会因改写丢失字面导致高置信误判为未命中，不采用 |
| D2 | FAQ 匹配策略与阈值 | 规范化精确/别名哈希命中记 1.0；中文/字符二元组 Dice 模糊匹配，初值 `threshold=0.86`、`ambiguity-margin=0.04`、最短 6 字；歧义/低置信一律回落 RAG；阈值须经评测集校准后才能置 `on` | 引入 embedding 语义匹配会重新引入嵌入依赖与成本、阈值难解释，P0 不做 |
| D3 | FAQ 管理形态与答案长度 | 知识库详情新增「FAQ」页签：增删改查、启停、别名（≤10）、可选生效起止日期；写接口带 `?revision=` 乐观锁（冲突 409 带 `currentRevision`）；答案上限 **2000 字**（与 `MAX_SNAPSHOT=2000` 对齐）；物理删除 + 审计哈希不落正文 | 仅接口无 UI 不满足运营可用性；答案超长会导致引用快照截断与 FAQ 原文不一致，故以 2000 字为硬上限 |
| D4 | ES 不可用时入库语义 | 目标形态：**文档可 READY，登记补偿，检索该库自动走本地降级**；首版 `async-ingest-enabled=false` 保持现有 fail-fast，补偿链路验收后再打开 | 始终 fail-fast 会让 ES 抖动直接导致解析/嵌入重复消耗；只异步无护栏会静默漏召回，"异步 + 强制本地降级"是唯一安全组合 |
| D5 | 补偿数据模型与并发控制 | 单表 `kb_es_sync`：`(series_id, document_id)` 唯一，`document_id=0` 仅表示系列级删除；含 `revision`、`lease_token`、`synced_revision`、`failure_type`、`index_uuid`；worker 与 `syncNow` 共享行租约；ES 侧用 external version + 显式按 ID 删除（活系列）防止乱序与误删；异常按可重试/永久/过期分型 | 按分块/事件存 payload 会带来顺序与表膨胀；`delete_by_query` 用于活系列会误删并发新写入的分块，禁止 |
| D6 | 对账方式与运维闭环 | 租约调度每 10 分钟按库比对"MySQL 有效分块计数/文档集合 vs ES 聚合"；游标限流（每轮最多 200 库）；活系列只做文档级删除、系列级删除仅对已删/不存在系列；索引 `index_uuid` 变化识别重建；提供单系列摘要/手动对账/重试与全局总览接口；`PERMANENT` 失败不自动重试 | 只靠写路径补偿无法覆盖人工删索引、ES 数据丢失、索引被删除重建与历史漂移；缺少全局总览则毒丸失败不可见 |
| D7 | 灰度方式 | FAQ：`off → shadow（只记指标不改结果，且强制标记 match_source）→ on`；ES 补偿：表/worker 默认启用，异步入库 (`async-ingest-enabled`) 独立开关，验收后打开 | 直接默认生效无法回滚与对比 |
| D8 | 未命中问题池/FAQ 分析 | 本阶段只出 Micrometer 指标与审计，不落原始问题池；后续如做需先定 PII 脱敏与保留期 | 查询可能含姓名/金额，直接落库有隐私与保留期风险 |
| D9 | 交付顺序与产品门禁 | **先交付批次 1（ES 补偿），再交付批次 2（FAQ）**；FAQ 开工前置门禁 A0：明确内容维护 owner、导入首批签字 FAQ 种子、建立评测集（含薪酬计算类负例）与基线指标，A0 未过不做 FAQ 代码交付 | FAQ 无内容运营即上线会产生过期/错误答案；ES 补偿独立可验收且消除现有静默漏索引风险，优先级更高 |
| D10 | 残余窗口承诺口径 | 接受外部可见的有限残余：ES 故障期间已停用/删除的数据在 ES 中可能残留，直至恢复后补偿清理或对账修复，窗口 ≤ 对账周期 + 清理时间；通过护栏保证**不静默漏召回**，通过告警/总览暴露**残留**；不承诺"零窗口" | 若产品要求删除立即可见，需同步阻塞删除或引入双读校验，代价高且无法在 ES 完全不可用时成立 |

> 未获拍板前，按表内"推荐方案"实施；D2 阈值为待校准初值，不视为已定档。

## 三、现状与差距（代码证据）

| 能力 | 现状 | 证据 |
| --- | --- | --- |
| FAQ 层 | 无 FAQ 表、服务、接口与匹配逻辑；检索入口无条件执行查询嵌入后再进入多路召回 | `KbSkillService.java:243,283`；`KbRetrievalService.java:143-190` |
| 原始问题入口 | `kb_search` 的 `query` 参数由模型填写（描述"检索问题，1 到 200 字"），工具层拿不到用户原文；每轮上下文 `sessionContext` 已可注入对象但未放原始问题；节点上下文会复制会话级键 | `KbQueryTools.java:62-78,114,120`；`PayrollChatService.java:670-678,799-817,2165-2190` |
| 直接答案与成本 | 高频固定问题也要走嵌入、ES/BM25、RRF、重排与阈值准入，答案受召回波动影响 | `KbSkillService.java:283-300`；`KbRetrievalService.java` `fuse/rerank` |
| 引用契约 | `KbCitationCollector` 只接受 `chunk_id>0` 或 `document_id>0` 的命中；FAQ 无合成来源字段；快照上限 `MAX_SNAPSHOT=2000`，超长内容会被截断 | `KbCitationCollector.java:31,168,273`；`Citation.java` |
| 启用文档 ES 失败 | `enable()` 先置 READY/ACTIVE，`indexChunks` 抛异常后仅写一条审计 `"ES 重建失败：..."`，无补偿、无状态变化 | `KbDocumentService.java:432-456` |
| ES 删除静默跳过 | `deleteDocument/deleteSeries` 在 `available()` 为 false 时直接 return；`deleteByTerm` 非 2xx/IO 只 warn 不抛错；无外部版本控制 | `KbElasticsearchService.java:218-229,394-409` |
| 停用/删除路径 | `disable()`、`deleteInternal()`、系列 `delete()` 依赖静默删除；ES 故障时残留索引 | `KbDocumentService.java:395,413,419,432,580`；`KbSeriesService.java:305-320` |
| 入库 ES 失败 | `KbIngestService.run` 在 ES 启用且不可用时抛 `PayrollException` 使任务失败并清理分块，bulk 失败也整任务失败，重试需重做解析/嵌入；清理兜底仍依赖静默删除 | `KbIngestService.java:70,90,151,165,181-214,225,235,360-380`；`KbTaskService.java:77,91-122,206,266-365` |
| 事务与持久层基线 | KB 写服务目前无 `@Transactional`；`TransactionRegistry` 为唯一权威登记表（40 项，含 L1/L2 与 migrated 标记），`TransactionWhitelistTest` 断言注解集合与登记一致；`MappedStatementVerifier.EXPECTED_STATEMENTS` 校验 MyBatis 语句数 | `TransactionRegistry.java`；`TransactionWhitelistTest.java`；`MappedStatementVerifier.java:52`；`MapperXmlParseTest.java:43` |
| 残余漂移 | 无"MySQL 有效分块 ↔ ES 文档"对账；人工删 ES 文档、索引重建或恢复期丢失只能人工全量重建 | 全仓无相关对账逻辑 |
| 环境口径 | 运行时 MySQL-only、H2 已退役（v0.1 中"H2 MODE=MySQL 兼容性待验"表述作废）；单 Flyway 库集中在 `common` 目录 | `payroll-common/agents.md`；`db/migration/common/` 最大 V34 |

## 四、方案 A：FAQ 高置信直出

### 4.1 输入契约（原始问题优先）与处理链路

**契约**：FAQ 高置信直出的前提是拿到用户原始问法，不能依赖模型对 query 的改写。

- 在 `payroll-common` 的 agent 包新增 `KbSearchOrigin(String text)`（record/不可变类，只存本轮原始问题文本，不落审计/日志正文）。
- `PayrollChatService` 在每轮解析完用户输入、写入 `KbSearchScope` 附近（799–817）执行 `sessionContext.put(KbSearchOrigin.class, new KbSearchOrigin(question))`，并在每轮开头与其他上下文对象（trace/citation/budget）一同清理，避免挂上一轮值。
- 所有子流程/节点上下文构造处（`executeFlowNode` 2165–2190 及团队/流程/图节点复制会话级键的 builder）必须复制 `KbSearchOrigin`；实施时用 grep 校验所有 `RuntimeContext` 构造点，缺失复制的节点按 `QUERY_FALLBACK` 处理但列为缺陷修复项。
- `KbQueryTools.execute`（89–131）读取 `context.get(KbSearchOrigin.class)`：
  - 有值：内部参数 `original_query` = 原文 `trim()` 后截断到 501 字符（501 即"过长哨兵"）；`cacheKey` 由 `(query, series_ids, top_k)` 扩展为包含 `original_query`，避免不同原文命中同一预算缓存。
  - 无值（本地工具调试、旧调用方、未复制上下文的节点）：不传 `original_query`。
- `KbSkillService.search` 计算 FAQ 输入 `faqInput`：
  - `original_query` 存在且去除首尾空白后长度 1–500：`NFKC + 小写 + 合并空白 + 去首尾标点` 规范化后作为 FAQ 匹配输入，`match_source=ORIGINAL`。
  - 长度 501（过长哨兵）或实际 >500：**跳过 FAQ 匹配**，指标 `result=too_long`，`match_source=ORIGINAL`，继续原 RAG。
  - `original_query` 缺失：用 `query` 同样规范化后匹配，但 `match_source=QUERY_FALLBACK`，并单独打点，便于上线初期识别上下文未贯通率；`shadow` 阶段必须同时记录 `match_source`，`QUERY_FALLBACK` 比例过高不得切 `on`。
  - 若后续存在 Web 侧与 agent 侧版本错位（旧 Web 不认识 `original_query`），未知字段被忽略即自然回落旧行为，不破坏兼容。

```
PayrollChatService 每轮：sessionContext.put(KbSearchOrigin, question)
  ->（复制到节点 RuntimeContext）
KbQueryTools.search(query, series_ids, top_k)  // 内部参数附加 original_query
  -> KbSkillService.search(user, args)
      1. 解析 query / series_ids / top_k / original_query
      2. 现有可读库与状态解析（targets、denied_series）
      3. FAQ 层（payroll.kb.faq.mode）
         off    -> 跳过
         shadow -> 计算匹配并记指标/日志（含 match_source），不改变响应，继续第 4 步
         on     -> 命中高置信且唯一：组装 FAQ 响应返回（不 embed、不检索）
                   未命中/低置信/歧义/时效外/过长/异常：继续第 4 步
      4. 现有流程：检索主题门禁、embedQuery、并行多库召回、合并、引用、诊断
```

- FAQ 层放在**权限解析之后、`embeddingService.embedQuery(query)` 之前**，是同时满足"不越权"和"命中省成本"的唯一位置。
- `KbContextPrefetcher`、团队节点 KB 检索都经同一 `KB_SEARCH` 内部通道，自动复用；它们必须能够读到 `KbSearchOrigin`，否则按 `QUERY_FALLBACK` 并在上线验收中列为不达标。
- 知识库详情「检索测试」接口 `POST /api/kb/series/{seriesId}/retrieval/test` 走 `KbRetrievalService.search`，P0 不叠加 FAQ；P1 再决定是否展示 FAQ 命中列。

### 4.2 数据模型（`V36__kb_faq.sql`，预留）

问题与别名收拢为**一张词条表 + 一个库内唯一键**，避免"主问题唯一键"与"别名唯一键"分裂导致同库内主问题与别名撞车；答案长度与引用快照上限对齐。

```sql
CREATE TABLE kb_faq (
    faq_id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    series_id      BIGINT        NOT NULL,
    question       VARCHAR(500)  NOT NULL,
    answer         VARCHAR(2000) NOT NULL,
    status         VARCHAR(16)   NOT NULL DEFAULT 'ACTIVE',
    effective_from DATE          NULL,
    effective_to   DATE          NULL,
    revision       BIGINT        NOT NULL DEFAULT 1,
    created_by     BIGINT        NOT NULL,
    updated_by     BIGINT        NOT NULL,
    created_at     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at     TIMESTAMP     NOT NULL DEFAULT CURRENT_TIMESTAMP,
    KEY idx_kb_faq_series_status (series_id, status),
    KEY idx_kb_faq_series_updated (series_id, updated_at)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE kb_faq_term (
    term_id         BIGINT AUTO_INCREMENT PRIMARY KEY,
    faq_id          BIGINT       NOT NULL,
    series_id       BIGINT       NOT NULL,
    term_type       VARCHAR(16)  NOT NULL,  -- QUESTION / ALIAS
    term_text       VARCHAR(500) NOT NULL,
    normalized_term VARCHAR(500) NOT NULL,
    term_hash       CHAR(64)     NOT NULL,
    created_at      TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE KEY uk_kb_faq_term (series_id, term_hash),
    KEY idx_kb_faq_term_faq (faq_id),
    KEY idx_kb_faq_term_series (series_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
```

- 规范化：Unicode NFKC、转小写、合并并去除首尾空白、去除首尾 Unicode `P*` 标点；`term_hash` 为规范化文本的 SHA-256 十六进制小写。规范化后长度 >500 或为空拒绝保存。
- 每条 FAQ 至少 1 条 `QUESTION` 词条，`ALIAS` ≤10（共 ≤11 词条）；`QUESTION` 文本即 `kb_faq.question`，编辑时同步重建词条（同一事务内删旧插新）。
- 唯一性：`uk_kb_faq_term(series_id, term_hash)` 覆盖问题与别名；服务层先预检，DB `DuplicateKeyException` 捕获转换为 `PayrollConflictException`（409，携带冲突的 `term_text`/所属 `faq_id`，不跨库泄露）。跨系列允许同问，匹配阶段按歧义规则处理。
- `revision`：每次更新/启停/删改词条 +1；`PUT/DELETE` 必须携带 `?revision=`（沿用仓库现有写 API 乐观并发约定：不匹配返回 409 + `currentRevision`）。
- 答案 1–2000 字符（按 `String.length()` 计，保存前校验）：与 `KbCitationCollector.MAX_SNAPSHOT=2000` 对齐，保证 FAQ 引用快照无需截断即可保存完整标准答案。
- 删除：单事务内删 `kb_faq_term` 与 `kb_faq`（物理删除）；引用走快照，不依赖 FAQ 行存活。写服务 `KbFaqWriteService` 的 `@Transactional` 方法与新增 MyBatis 语句分别登记 `TransactionRegistry` 与 `MappedStatementVerifier.EXPECTED_STATEMENTS`。

### 4.3 匹配算法（`KbFaqMatcher` + `KbFaqService`）

输入：由 4.1 得到的 FAQ 问题文本（带 `match_source`）、可读且状态 `ACTIVE` 的目标库集合 `targets`、业务日期 `today`（复用检索现有业务时区）。

1. **精确与别名**：对规范化文本求 `term_hash`，一次查询目标库内 `kb_faq_term` 命中行并关联 `kb_faq` 过滤 `status='ACTIVE'`、`effective_from/to` 覆盖 `today`。
   - 唯一 FAQ 命中：匹配类型 `EXACT`（`term_type=QUESTION`）或 `ALIAS`（`term_type=ALIAS`），分数 1.0，直出。
   - 命中多个不同 FAQ（含跨库同问不同答；同库同词条已由唯一键排除）：判歧义 `ambiguous`，不直出，回落 RAG；本次已显式收窄到单库且单库唯一时仍可命中。
2. **模糊匹配**（仅精确/别名未命中时）：
   - 条件：规范化文本长度 ≥ `fuzzy-min-length`（默认 6）；按库加载 `kb_faq_term` 候选（`QUESTION` 与 `ALIAS` 都参与，只读词条表，不读答案正文）关联有效 FAQ；单库词条数超过 `max-terms-per-series`（默认 2000）时跳过该库模糊匹配并记指标 `result=candidate_limit`，精确/别名匹配不受该上限影响。
   - 相似度：规范化文本的字符二元组集合 Dice 系数 `2*|A∩B|/(|A|+|B|)`。
   - 命中需同时满足：`score >= fuzzy-threshold`（初值 0.86）且与第二名不同 FAQ 的分差 `>= ambiguity-margin`（初值 0.04）；否则 `miss` 或 `ambiguous`。
3. **结果约束**：
   - 只返回 1 条 FAQ 命中（不按 `top_k` 扩量），`score/relevance` 取匹配分数。
   - 时效不覆盖 `today`、状态非 `ACTIVE`、所属库不可读或非 `ACTIVE` 的 FAQ 不参与。
   - FAQ 层任何 `RuntimeException` 只记 warn + `result=error` 指标并回落原 RAG，不允许因 FAQ 让 `kb_search` 失败；权限拒绝逻辑沿用原路径。

### 4.4 `kb_search` 响应契约（兼容扩展）

命中时保持现有包络，仅扩展字段，不改变 `status`/`data.results` 既有消费者：

```json
{
  "status": "OK",
  "data": {
    "query": "年假怎么申请",
    "faq_matched": true,
    "match_source": "ORIGINAL",
    "results": [
      {
        "series_id": 12,
        "series_name": "人事制度",
        "hits": [
          {
            "chunk_id": 0,
            "document_id": 0,
            "faq_id": 108,
            "source_type": "FAQ",
            "question": "年假如何申请？",
            "document_name": "常见问题",
            "title_path": "年假如何申请？",
            "content": "<FAQ 标准答案原文，≤2000 字>",
            "score": 1.0,
            "relevance": 1.0,
            "routes": ["FAQ_EXACT"],
            "point_id": "K1"
          }
        ]
      }
    ],
    "denied_series": [],
    "truncated": false,
    "degraded": false,
    "diagnostics": {
      "engine": "FAQ",
      "match_type": "EXACT",
      "match_source": "ORIGINAL",
      "faq_id": 108,
      "score": 1.0,
      "took_ms": 4
    }
  }
}
```

- `match_source`：`ORIGINAL` / `QUERY_FALLBACK`；影子与开启期都在诊断中返回（`faq_matched=false` 时诊断记录 `result` 以便观测）。RAG 回落响应结构不变。
- `KbQueryTools` 的 `hitCount` 按 `results[].hits` 计数，`status=OK` 且命中数 >0 会原样交给模型并采集引用；更新 `@Tool` 描述：`source_type=FAQ` 时按 `content` 作为知识库标准答案回答、保留引用，不补充未给出的前提/金额/日期。
- `KbCitationCollector` 扩展：
  - 允许 `faq_id > 0` 的条目在 `chunk_id/document_id` 为 0 时入库，去重键 `seriesId:faq:{faqId}`；
  - `Citation` 新增 `sourceType`（默认 `CHUNK`）与 `faqId`（默认 0），保留旧构造器；旧消息缺字段按 `CHUNK` 渲染；
  - FAQ 引用快照保存 `answer` 全文（≤2000 即完整，不再触发 `MAX_SNAPSHOT` 截断）、问题、查询、检索时间；FAQ 引用不受 `lowConfidence` 字面重叠护栏误伤（置信度由匹配阈值显式给出）；
  - 前端引用卡片按 `source_type=FAQ` 显示「FAQ 标准答案」标识，详情弹窗展示快照内容。
- `point_id` 仍由 `KbSkillService` 按最终 hits 顺序生成，保证正文 `[n]` 与引用序号一致。

### 4.5 管理接口、权限与审计

新 `KbFaqController`，前缀 `/api/kb/series/{seriesId}/faqs`：

| 方法与路径 | 权限 | 说明 |
| --- | --- | --- |
| `GET /` | `requireRead` | 分页/关键字/状态筛选列表，返回问题、别名、状态、生效期、`revision`、更新时间 |
| `POST /` | `requireMaintain` | 新建；校验问题 1–500 字、答案 1–2000 字、别名 ≤10 且各 ≤500 字规范化后非空、日期顺序、系列内词条唯一 |
| `PUT /{faqId}?revision=` | `requireMaintain` | 编辑问题/答案/别名/状态/生效期；`revision` 不匹配返回 409 + `currentRevision`；成功后 `revision+1` |
| `DELETE /{faqId}?revision=` | `requireMaintain` | 乐观锁校验后物理删除 FAQ 与词条，失败返回 409 + `currentRevision` |

- 审计：`kb.faq.create` / `kb.faq.update` / `kb.faq.delete`（若仓库审计枚举要求新增值，按审计模块约定登记并补测试），对象 `kb_faq`，记录 `faq_id`、系列、状态/别名数量变化、`revision`、`question_hash`、`answer_hash`、`answer_length`；**不落答案与问题正文**。
- 列表/详情只要求读权限；写权限与文档维护一致，不新增权限码；接口测试需覆盖无权限 403、跨系列越权、乐观锁 409、重复词条 409。
- 审计哈希、DTO 与响应中不回显答案全文到日志。

### 4.6 配置、观测与灰度

`application-common.yml` 的 `payroll.kb.faq` 下新增：

| 配置项 | 环境变量 | 默认 | 说明 |
| --- | --- | --- | --- |
| `payroll.kb.faq.mode` | `PAYROLL_KB_FAQ_MODE` | `off` | `off` / `shadow` / `on` |
| `payroll.kb.faq.fuzzy-threshold` | `PAYROLL_KB_FAQ_FUZZY_THRESHOLD` | `0.86` | 待校准初值 |
| `payroll.kb.faq.ambiguity-margin` | `PAYROLL_KB_FAQ_AMBIGUITY_MARGIN` | `0.04` | 与第二名最小分差 |
| `payroll.kb.faq.fuzzy-min-length` | `PAYROLL_KB_FAQ_FUZZY_MIN_LENGTH` | `6` | 短问句仅允许精确/别名 |
| `payroll.kb.faq.max-terms-per-series` | `PAYROLL_KB_FAQ_MAX_TERMS` | `2000` | 单库模糊候选词条上限，超过记 `candidate_limit` |

- 指标：`payroll.kb.faq.match`（counter，tag `mode`、`result=exact|alias|fuzzy|miss|ambiguous|candidate_limit|too_long|error`、`match_source=ORIGINAL|QUERY_FALLBACK`）；`payroll.kb.faq.latency`（timer）。不记录原始问题到指标 tag；日志只打 `series_id/faq_id/match_type/score/match_source/result`，避免扩大 PII 面。
- 产品 KPI 基线（切 `on` 前在 `shadow` 采集并记录）：FAQ 命中率（精确/别名/模糊分别）、薪酬计算类负例零误直出、`kb_search` 平均延迟与嵌入/ES 调用次数下降、模型调用成本不变（不因 FAQ 增加 LLM 调用）；阈值校准与门禁见 A0/A5。
- 影子期验收：用现有金标/薪酬问题集 + FAQ 评测集跑 `shadow`，同时检查 `QUERY_FALLBACK` 占比、薪酬计算类问句零直出、误命中可接受后，才由 owner 签字把 `mode` 切 `on`。
- 回滚：`mode=off` 即恢复原链路；已产生的 FAQ 引用为历史快照，不受回滚影响。

## 五、方案 B：ES 索引补偿与对账

### 5.1 一致性模型、补偿表与事务边界

- **期望状态由 MySQL 现态推导**：`kb_document` 未删除且 `READY`，且存在 `status='ACTIVE'` 的 `SINGLE/CHILD` 分块 → `UPSERT`；否则（DISABLED/FAILED/DELETED/无有效分块/系列已删）→ `DELETE`。
- **补偿表**（`V35__kb_es_sync.sql`；规格原编号 V36，批次 1 实际使用 V35）：

```sql
CREATE TABLE kb_es_sync (
    sync_id             BIGINT AUTO_INCREMENT PRIMARY KEY,
    series_id           BIGINT       NOT NULL,
    document_id         BIGINT       NOT NULL DEFAULT 0,
    desired_state       VARCHAR(16)  NOT NULL,          -- UPSERT / DELETE
    revision            BIGINT       NOT NULL DEFAULT 1,
    synced_revision     BIGINT       NULL,
    sync_status         VARCHAR(16)  NOT NULL DEFAULT 'PENDING', -- PENDING/PROCESSING/SYNCED/FAILED
    attempts            INT          NOT NULL DEFAULT 0,
    next_retry_at       TIMESTAMP(3) NULL,
    lease_until         TIMESTAMP(3) NULL,
    lease_token         VARCHAR(36)  NULL,
    failure_type        VARCHAR(16)  NULL,              -- TRANSIENT / PERMANENT
    last_error_code     VARCHAR(64)  NULL,
    last_error          VARCHAR(500) NULL,
    index_uuid          VARCHAR(64)  NULL,
    last_synced_at      TIMESTAMP(3) NULL,
    created_at          TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at          TIMESTAMP(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_kb_es_sync_target (series_id, document_id),
    KEY idx_kb_es_sync_due (sync_status, next_retry_at),
    KEY idx_kb_es_sync_series (series_id, sync_status),
    KEY idx_kb_es_sync_lease (sync_status, lease_until)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
```

- 时间列统一 `TIMESTAMP(3)`；`KbEsSyncStore` 所有写入的 `Instant` 先 `truncatedTo(MILLIS)`，避免 MySQL 对小数秒四舍五入把 `next_retry_at` 推到查询时刻之后（曾导致 `findDue`/`claim` 到期判定失效）。

- `document_id=0` 仅表示系列级删除意图；活系列的文档删除一律按 `document_id>0` 行处理。
- **`markDirty(seriesId, documentId, desiredState)` 语义**（在 DB 事务内执行）：
  - 无行：插入 `revision=1, PENDING, attempts=0, desired_state=..., next_retry_at=now`；
  - 有行且处于 `PROCESSING` 且租约未过期（`lease_until >= now`）：保留 `sync_status='PROCESSING'`、`lease_until`、`lease_token`，仅更新 `desired_state`、`revision = revision + 1`、`failure_type=NULL`、`last_error=NULL`/`last_error_code=NULL`（在途 worker 的成功 CAS 会因 revision 不匹配而失败，租约到期后按最新 revision 重领，避免双写）；
  - 其他状态（`PENDING/SYNCED/FAILED` 或租约已过期）：更新 `desired_state`，`revision = revision + 1`，`sync_status='PENDING'`，`attempts=0`，`next_retry_at=now`，清空 `lease_until/lease_token/failure_type/last_error_code/last_error`，保留 `synced_revision` 便于判断是否曾同步。
  - 当 `es-enabled=false` 或 `payroll.kb.es-sync.enabled=false` 时 `markDirty` 为空操作（不写表）。
- **事务边界与仓库约束**：
  - 新增 `KbIndexStateTx`（与 KB 写服务同模块，`@Transactional` 方法粒度覆盖"业务状态写 + `markDirty`"），由现有 KB 写服务在同一个 Spring 事务中调用；涉及多语句写入的服务方法（`KbIngestService.run` 终态更新、`KbDocumentService.enable/disable/delete/deleteInternal/reparse`、`KbSeriesService.delete`、`KbTaskService.createIngest/reparse/失败恢复`）按需补 `@Transactional` 或迁移到 `KbIndexStateTx` 组合方法。
  - 所有新增 `@Transactional` 方法必须登记到 `TransactionRegistry`（保持 L1/L2 与 `migrated` 口径），`TransactionWhitelistTest` 必须通过；新增 MyBatis XML 语句同步登记 `MappedStatementVerifier.EXPECTED_STATEMENTS`，`MapperXmlParseTest` 必须通过。
  - **ES 网络调用绝不放进 DB 事务**：事务内只做 DB 状态与 `markDirty`；事务提交后由调用方或 `TransactionSynchronization.afterCommit` 触发一次 `syncNow`（5.4）。
  - 若个别旧路径因嵌套事务/自调用暂不能合并，降级为"先 DB 状态提交、提交后立即 `markDirty`"，中间崩溃窗口由对账兜底，并在审计中列为已知缺口而不是静默接受。
- **检索护栏**（判定必须反映"是否真的同步到当前 revision"）：

```
esUsable(seriesId) = elasticsearchService.enabled()
    && elasticsearchService.available()
    && !esSyncStore.hasUnsynced(seriesId)

hasUnsynced(seriesId) = 存在 (series_id=seriesId) 的 kb_es_sync 行满足：
    sync_status IN ('PENDING','PROCESSING','FAILED')
 OR (desired_state='UPSERT' AND (synced_revision IS NULL OR synced_revision < revision))
```

  - 未同步期间该库**完全走现有本地召回降级路径**，不把 ES 部分索引结果与本地结果拼接；诊断新增 `es_skipped_reason`：`ES_DISABLED` / `ES_UNAVAILABLE` / `ES_SYNC_PENDING`，并新增指标 `payroll.kb.es.retrieval.fallback`（tag `reason`）。
  - 承诺按 D10：已停用/删除数据在 ES 的短期残留由 hydration 过滤与补偿清理兜底并通过告警暴露，不算静默漏召回。

### 5.2 严格 ES 方法、异常分型与外部版本围栏

现有 `KbElasticsearchService` 读路径（`search/keywordSearch/available`）行为不变；写路径收敛到严格方法：

- **类型化异常**（新增 KB 异常类，继承现有 `PayrollException` 体系或独立运行时异常，按**异常类型**分支，不匹配 message 文本）：
  - `KbEsTransientException(String code, boolean global)`：可重试。`global=true` 表示整体不可用/连接失败/超时/集群级拒绝（`cluster_block_exception`、`unavailable_shards_exception`、IO/connect timeout）；`global=false` 表示单文档可重试（如 `es_rejected_execution_exception` 429、个别分片 503）。
  - `KbEsPermanentException(String code)`：不可重试的映射/参数类错误（如 `mapper_parsing_exception`、`illegal_argument_exception`、向量维度不符、缺向量导致无法索引）。
  - `KbEsStaleExecutionException(String code)`：本次执行已过期（revision 已被更新、或 ES 版本显示已有更高版本、或系列级删除发现系列仍存活 `SERIES_STILL_ALIVE`）。
  - 错误分类依据 ES 响应 JSON 中 `error.type`（bulk item 的 `error.type` 与顶层错误）及 HTTP 状态，映射表写成独立工具并单测覆盖。
- **严格方法**（`KbElasticsearchService` 新增；旧的无返回值 `indexChunks/deleteDocument/deleteSeries` 迁走所有生产调用后删除或仅保留 `@VisibleForTesting`/测试包，不保留两套可绕过路径）：
  - `indexDocumentStrict(seriesId, documentId, revision, name, ext, chunks)`：真实执行 `ensureIndex()`（索引不存在则创建，使用现有 mapping）、`_bulk`、`_refresh`；每个分块写入带 external version：bulk action 元数据带 `_id=chunk.id()`、`version=revision`、`version_type=external`；缺少有效向量的可检索分块、非 2xx、bulk 任一 item 失败、刷新失败都抛类型化异常（`version_conflict` 特殊处理见下）；成功返回写入/跳过计数。
  - `deleteDocumentStrict(seriesId, documentId, revision)`：先按 `seriesId + documentId` 查出该文档在 ES 的当前分块 ID（ES 查询与 MySQL 现态取并集），对每个分块执行**带 external version 的显式按 ID 删除**（`version=revision, version_type=external`，`refresh=true`）；404/`not_found` 视为成功；ES 未启用才算成功空操作；启用时不可用或非 2xx 抛类型化异常。**禁止对活系列使用 `delete_by_query`**（会误删并发新 revision 写入的分块）。
  - `deleteSeriesStrict(seriesId)`：仅用于系列已删除/不存在的清理，允许 `delete_by_query?refresh=true&conflicts=proceed`（与现有 `deleteByTerm` 类似但失败必须抛类型化异常，非 2xx/IO 不再仅 warn）。
  - `currentIndexUuid()`：读取 `GET /{index}` 返回的 `uuid`（失败按 transient 处理，索引不存在时按需创建），用于识别索引被删除重建。
  - `version_conflict` 处理：对冲突分块/文档读取 ES 当前 `_version`（`GET /{index}/_doc/{id}` 返回的 `_version` 字段；B1 需在真实 ES 上实测确认删除 tombstone 与版本读取行为与口径）；当前版本 `== revision` → 视为幂等成功（上次已写/已删）；`> revision` → 抛 `KbEsStaleExecutionException`，由 worker 放弃本次回写交由下一轮按最新现态处理。
- **整文档幂等同步**：
  - `UPSERT`：读取文档与 `ACTIVE` 的 `SINGLE/CHILD` 分块 → 按 ID 删除该文档 ES 中已有旧分块（external version，旧分块集合来自 ES 按 documentId 查询）→ 写入新全集（external version，不重新解析/嵌入）。
  - `DELETE`：`document_id>0` 调 `deleteDocumentStrict`；`document_id=0` 调 `deleteSeriesStrict`。
  - 外部版本保证：即使同一文档两次同步乱序到达 ES，旧 revision 的写/删都会被 ES 拒绝为 `version_conflict`，不会覆盖新状态；重复执行结果一致。
- **B1 风险验证项**：external version 的删除（tombstone 保留 `index.gc_deletes` 默认 60s）在"删除后是否允许更高 revision 重新写入"以及"删除 tombstone 过期后旧 revision 是否会复活"上必须用真实 ES（生产 8.19 / 本机测试集群）验证；若验证发现语义不满足，回退方案为：仅 `indexDocumentStrict` 使用 external version + `deleteDocumentStrict` 之前先做"租约 + revision 复核"，同时将 worker 租约续期/心跳纳入 B1，并记录决策。

### 5.3 写入路径接入

| 写路径（含关键位置） | DB 状态动作 | 补偿登记（同事务） | 提交后立即同步策略 |
| --- | --- | --- | --- |
| 入库成功 `KbIngestService.run`（70，状态 90/151/165/214/225/235/380） | 分块写入、文档 READY、任务 SUCCEEDED | `UPSERT(series, doc)` | 先 `markDirty` 提交，再 `syncNow`；ES 写失败：`async-ingest-enabled=true` 保持 READY/任务成功、行留 `PENDING`；`false`（首版默认）向调用方抛出并走失败清理分支 |
| 入库失败/取消清理 `KbIngestService`（360–368） | 删分块、文档 PENDING/FAILED、任务失败/取消 | `DELETE(series, doc)` | 提交后 `syncNow` 严格删除；失败留 `PENDING`，不再依赖静默 return |
| 开始重解析/重新入库 `KbDocumentService.reparse:413`、`KbTaskService.createIngest:77`（91–122,206,266–365） | 文档置 PENDING（清/停用旧分块） | `DELETE(series, doc)` | 先清旧索引意图，避免任务中断后旧索引残留；重新 READY 后再登记 `UPSERT` |
| 启用文档 `KbDocumentService.enable:432` | 分块 ACTIVE、文档 READY | `UPSERT(series, doc)` | 去掉仅审计 `"ES 重建失败"` 的吞错；提交后 `syncNow`，失败留 `PENDING`，不向用户抛 ES 故障 |
| 停用文档 `KbDocumentService.disable:419` | 分块 INACTIVE、文档 DISABLED | `DELETE(series, doc)` | 提交后 `syncNow`，失败留 `PENDING` |
| 删除文档 `KbDocumentService.delete:395` / `deleteInternal:580` | 软删文档、删分块 | `DELETE(series, doc)` | 同上 |
| 删除系列 `KbSeriesService.delete:305` | 软删文档、删分块/任务/成员/配置、删系列；同事务删除该系列所有 `document_id>0` 的同步行并 upsert `document_id=0` 行 | `DELETE(series, 0)` | 提交后 `syncNow` 严格系列删除，失败留 `PENDING`；系列删除后 worker 仍按 `series_id` 清理 |

- `KbDocumentService.enable/disable/delete` 等若存在嵌套调用（例如 `deleteInternal` 由其他方法调用），需保证事务传播为 `REQUIRED` 且自调用不绕过代理；实施时逐个确认并补集成测试。
- `KbTaskService` 失败恢复与重试路径中的所有状态变更点（含任务取消）都需复查是否触发 `markDirty`。

### 5.4 补偿 Worker、`syncNow` 与状态机

`KbEsSyncService` + `KbEsSyncWorker`：

1. **调度**：固定延迟 `poll-interval-seconds`（默认 15s），通过 `JobLeases.runIfAcquired("kb.es-sync", ...)` 保证集群单节点执行；单次取到期行上限 `batch-size`（默认 20）。
2. **行租约认领**（worker 与 `syncNow` 共用同一方法）：
   ```sql
   UPDATE kb_es_sync
      SET sync_status='PROCESSING', lease_token=:token, lease_until=:now + :ttl, updated_at=:now
    WHERE sync_id=:id
      AND revision=:r
      AND ( sync_status IN ('PENDING')
            OR (sync_status='PROCESSING' AND (lease_until IS NULL OR lease_until < :now)) )
      AND (next_retry_at IS NULL OR next_retry_at <= :now)
   ```
   影响行数 1 才算认领成功；worker 每批选取候选后逐行 CAS 认领，竞争失败跳过。`syncNow` 对同一行同样先 CAS 认领（仍要求租约空闲或已过期，仅忽略 `next_retry_at` 以支持立即重试），认领不到说明有 worker 在途，直接返回当前行状态不重复执行。
3. **执行前复核**：认领后先按 `document_id` 读取 **MySQL 当前状态**推导实际动作（不信 `desired_state` 快照）：
   - `document_id>0`：文档当前若未删且 READY 且有活跃分块 → 实际执行 `UPSERT`；否则 `DELETE`。
   - `document_id=0`：检查系列是否确实已删除/不存在；若系列仍存活 → 抛 `KbEsStaleExecutionException("SERIES_STILL_ALIVE")`：不执行删除，释放租约并按现态修正该行（系列仍存活则删除该系列级行；仍有 READY 文档由对账补齐），避免循环重试。
   - 发起 ES 调用前再次读取该行确认 `revision` 未变且 `lease_token` 仍匹配；否则直接中止（不更新行，交下一轮）。
4. **外部版本**：`indexDocumentStrict/deleteDocumentStrict` 使用认领时的 `revision=r` 作为 external version；若遇到 `KbEsStaleExecutionException`（ES 版本更高），中止本次执行且不标记 SYNCED。
5. **成功 CAS**：
   ```sql
   UPDATE kb_es_sync
      SET sync_status='SYNCED', synced_revision=:r, attempts=0, failure_type=NULL,
          last_error_code=NULL, last_error=NULL, index_uuid=:uuid,
          last_synced_at=:now, lease_until=NULL, lease_token=NULL, updated_at=:now
    WHERE sync_id=:id AND revision=:r AND lease_token=:token
   ```
   影响行数 0（期间有新 `markDirty` 提高 revision 或租约被接管）→ 不覆盖，保持最新状态待下一轮；若行已是新版本 `PROCESSING`，新 worker 会按新 revision 执行。
6. **失败处理（按异常类型）**：
   - `KbEsTransientException(global=true)`：不增加 `attempts`、不把文档打入重试上限；本批提前结束；释放本行租约并置 `next_retry_at = now + retry-base-seconds`，`failure_type='TRANSIENT'`，日志限频。
   - `KbEsTransientException(global=false)`：`attempts+1` 指数退避 `min(retry-base-seconds * 2^(attempts-1), retry-max-seconds)`（默认 30s 起、上限 1800s）；达到 `max-attempts`（默认 8）置 `FAILED`、`failure_type='TRANSIENT'`、`last_error_code`；否则回 `PENDING` 并设 `next_retry_at`。CAS 条件同样含 `revision=:r AND lease_token=:token`。
   - `KbEsPermanentException`：立即置 `FAILED`、`failure_type='PERMANENT'`，记录 `last_error_code`/截断 `last_error`，释放租约；**不自动重试**，该系列检索因护栏持续走本地，靠告警与总览暴露，管理员修复源数据/映射后用 retry 接口显式重置。
   - `KbEsStaleExecutionException`：不记失败、不加 attempts；释放租约（回 `PENDING` 并按当前 revision 待重领；若因 ES 版本更高导致，下一轮以新 revision 幂等覆盖）。
   - 毒丸策略：`PERMANENT` 行只由人工 retry 或修复后重新写路径 `markDirty`（若对应文档被再次编辑/启停，`markDirty` 会重置为 `PENDING` 并清空失败类型）转出；对账不会自动重置 `PERMANENT`。
7. **`syncNow` 语义**：写路径事务提交后调用的一次同步尝试，走"取行 → 尝试认领 → 执行 → CAS 回写"同一路径；除"入库且 `async-ingest-enabled=false`"外，失败只落行状态并返回，不向已完成 DB 操作的用户抛 ES 故障；返回枚举（`SYNCED/PENDING/PROCESSING/FAILED/SKIPPED`）。
8. **清理**：`SYNCED` 行保留 `synced-retention-days`（默认 7 天）后由 worker/对账顺带删除（条件 `sync_status='SYNCED' AND updated_at < now - retention`）；`FAILED` 行不自动删除。`es-enabled=false` 时 worker 空转且 `markDirty` 不写表。

### 5.5 对账与运维接口

- **定时对账**：`KbEsSyncReconciler` 每 `reconcile-interval-minutes`（默认 10，0 关闭）在 `JobLeases.runIfAcquired("kb.es-reconcile", ...)` 下执行；每次最多处理 `reconcile-max-series`（默认 200）个未删除系列，按 `series_id` 游标（内存游标或从最小 id 起轮转，重启后从头开始，周期性覆盖全量）推进，避免单轮长时间占用；同时巡检已删系列但仍有同步行/残留索引的情况。
  1. MySQL 期望：`kb_document`（未删且 `READY`）按 `document_id` 统计 `ACTIVE` 的 `SINGLE/CHILD` 分块数；系列无 READY 文档则期望为空。
  2. ES 实际：按 `seriesId` 过滤、`chunkLevel in (SINGLE, CHILD)` 做 `documentId` 聚合计数（composite/分页，不一次性拉全量）；并读取 `currentIndexUuid()` 与同步行记录的 `index_uuid` 比对。
  3. 差异修复：
     - 活系列内：ES 缺失文档/计数不一致 → 登记文档级 `UPSERT(series, doc)`；ES 多出文档 → 登记文档级 `DELETE(series, doc)`；**活系列不使用系列级删除**。
     - 系列级：仅当系列已删除/不存在时登记 `DELETE(series, 0)`。
     - `index_uuid` 与最近 `last_synced_at` 对应的 `index_uuid` 不一致（索引被删除重建）→ 将该系列所有 READY 文档登记 `UPSERT`（`index_uuid` 在写入成功后更新）。
     - 已有 `PENDING/PROCESSING` 行不重置；`FAILED` 且 `failure_type='TRANSIENT'` 的行在超过 `failed-retry-minutes`（默认 60）后重新置 `PENDING`、`attempts=0`；`failure_type='PERMANENT'` 永不自动重置。
  4. 记录 `payroll.kb.es.reconcile.mismatch` 指标（tag `kind=missing|extra|count|uuid|series_stale`）与汇总日志；手动触发写审计。
- **深度对账（P1）**：按 `chunkId` 集合比对解决"文档计数相同但分块集合漂移"的极端情况；P0 以文档计数/集合为主，配合整文档"先按 ID 删旧分块再写新全集"与外部版本已覆盖常规失败模式。
- **接口**：
  - 全局 `KbEsSyncAdminController` 前缀 `/api/kb/es-sync`：

    | 方法与路径 | 权限 | 说明 |
    | --- | --- | --- |
    | `GET /overview` | 仅平台管理员（`platformAdmin`） | 全局同步概览：ES 是否启用/可用、各状态计数、`FAILED` 中 `PERMANENT/TRANSIENT` 分布、按系列 Top N 异常、最近对账时间与游标、最近 `es_skipped_reason` 降级计数、失败样例；错误摘要截断，不含凭据 |

  - 系列级 `KbEsSyncController` 前缀 `/api/kb/series/{seriesId}/es-sync`：

    | 方法与路径 | 权限 | 说明 |
    | --- | --- | --- |
    | `GET /summary` | `requireRead` | 返回该系列 `esUsable`、各状态计数、最近同步/对账时间、失败原因摘要（截断） |
    | `POST /reconcile` | `requireAdmin` | 立即对指定系列执行一次对账并入队修复，返回差异摘要；写审计 `kb.es.reconcile` |
    | `POST /retry` | `requireMaintain` | 将该系列 `FAILED` 行（含 `PERMANENT`）重置为 `PENDING`、`attempts=0`、清空失败类型；写审计 `kb.es.retry` |

- **前端最小可见入口**：知识库详情 `frontend/src/kb/views/SeriesDetailView.vue`（或 `OverviewTab.vue`）增加"索引同步"状态条：显示待同步/失败数量与最近对账时间；维护者可见「立即对账」「重试失败项」；管理台全局页（或该状态条聚合视图）展示 `/overview` 的失败/毒丸与全局降级计数。文档列表/详情对单个文档可显示同步状态标签（`PENDING/PROCESSING/FAILED` 时提示"当前该库检索使用本地索引"）。API 集中在 `frontend/src/kb/api/index.js`。

### 5.6 故障矩阵

| 场景 | 行为 |
| --- | --- |
| ES 宕机时启用文档 | DB 置 READY + 同事务 `kb_es_sync` PENDING；提交后 `syncNow` 失败留 PENDING，不吞错不抛给用户；该库检索走本地；worker 按 `global=true` 退避，恢复后自动补写 |
| ES 宕机时停用/删除文档/系列 | DB 立即不可见；ES 残留由 hydration 过滤兜底；补偿行 PENDING（活系列文档级/系列级删除语义正确），恢复后清理；期间该库走本地；符合 D10 残余窗口 |
| 入库时 ES 宕机（`async-ingest-enabled=true`） | 分块保留、文档 READY、任务成功、PENDING；检索本地；恢复后补写 |
| 入库时 ES 宕机（`async-ingest-enabled=false` 首版默认） | 保持现有 fail-fast：任务失败并清理分块；清理意图登记 DELETE，恢复后不残留 |
| Bulk 部分失败/刷新失败 | 严格方法抛类型化异常；transient 退避重试；整文档重写幂等（先按 ID 删旧分块再写全集） |
| 映射/参数/向量类错误 | `KbEsPermanentException` → FAILED/PERMANENT，不自动重试；护栏保持该系列本地降级；告警 + 总览 + 人工 retry |
| Worker 执行中崩溃/节点重启 | `lease_until` 过期后其他节点/下一轮按 CAS 重新认领；按当前 MySQL 现态重做 |
| Worker 慢 + 文档再次启停 | `revision` 递增，旧执行成功 CAS 因 revision/lease_token 不匹配失败不覆盖；ES 侧 external version 拒绝旧版本写入 |
| 删除与重新入库并发 | 活系列只做按 ID 删除 + external version；被误删风险由版本围栏与租约消除；不会用 `delete_by_query` 清掉新分块 |
| 同一文档 `syncNow` 与 worker 并发 | 同一行租约令牌 CAS，只有一个执行者；另一个直接跳过/返回状态 |
| 索引被删除重建 | 对账发现 `index_uuid` 变化 → 该系列全部 READY 文档重新 UPSERT；期间护栏仍按同步行状态降级 |
| 人工删了 ES 文档或丢失数据 | 定时对账计数不一致 → 自动登记文档级 UPSERT 修复 |
| FAQ 层异常/超时/候选超限 | 记指标日志，回落原 RAG，不影响检索可用性 |
| FAQ 跨库同问不同答 | 判歧义，不直出，回落 RAG；显式收窄单库时按单库唯一命中 |
| FAQ 已过生效期/已停用/原始问题过长 | 不参与匹配，回落普通检索（`result=too_long` 等指标可见） |

### 5.7 配置、观测、告警与回滚

`application-common.yml` 的 `payroll.kb.es-sync` 下新增：

| 配置项 | 环境变量 | 默认 | 说明 |
| --- | --- | --- | --- |
| `payroll.kb.es-sync.enabled` | `PAYROLL_KB_ES_SYNC_ENABLED` | `true` | 总开关；关闭时不写同步表、worker 空转（检索仍按现态，护栏无行即不降级）；仅 ES 启用时有意义 |
| `payroll.kb.es-sync.async-ingest-enabled` | `PAYROLL_KB_ES_SYNC_ASYNC_INGEST_ENABLED` | `false` | 首版保持 fail-fast；补偿验收通过后可切 `true`（D4） |
| `payroll.kb.es-sync.poll-interval-seconds` | `PAYROLL_KB_ES_SYNC_POLL_SECONDS` | `15` | worker 轮询间隔 |
| `payroll.kb.es-sync.batch-size` | `PAYROLL_KB_ES_SYNC_BATCH_SIZE` | `20` | 单轮处理条数 |
| `payroll.kb.es-sync.lease-seconds` | `PAYROLL_KB_ES_SYNC_LEASE_SECONDS` | `60` | 行级租约 |
| `payroll.kb.es-sync.max-attempts` | `PAYROLL_KB_ES_SYNC_MAX_ATTEMPTS` | `8` | 达上限置 FAILED（TRANSIENT） |
| `payroll.kb.es-sync.retry-base-seconds` | `PAYROLL_KB_ES_SYNC_RETRY_BASE_SECONDS` | `30` | 退避基数 |
| `payroll.kb.es-sync.retry-max-seconds` | `PAYROLL_KB_ES_SYNC_RETRY_MAX_SECONDS` | `1800` | 退避上限 |
| `payroll.kb.es-sync.reconcile-interval-minutes` | `PAYROLL_KB_ES_SYNC_RECONCILE_MINUTES` | `10` | 0 关闭定时对账 |
| `payroll.kb.es-sync.reconcile-max-series` | `PAYROLL_KB_ES_SYNC_RECONCILE_MAX_SERIES` | `200` | 单轮对账系列上限（游标推进） |
| `payroll.kb.es-sync.failed-retry-minutes` | `PAYROLL_KB_ES_SYNC_FAILED_RETRY_MINUTES` | `60` | FAILED(TRANSIENT) 自动再入队冷却 |
| `payroll.kb.es-sync.synced-retention-days` | `PAYROLL_KB_ES_SYNC_SYNCED_RETENTION_DAYS` | `7` | SYNCED 行清理 |

- **指标**：`payroll.kb.es.sync`（counter，tag `state=upsert|delete`、`outcome=success|failure|stale`、`failure_type=transient_local|transient_global|permanent`）；`payroll.kb.es.sync.pending`、`payroll.kb.es.sync.failed`（gauge，按 `failure_type` 可分辨毒丸）；`payroll.kb.es.sync.duration`（timer）；`payroll.kb.es.reconcile.mismatch`（counter，tag `kind`）；`payroll.kb.es.retrieval.fallback`（counter，tag `reason`）。
- **告警建议**（写入运维文档，阈值可按流量调整）：`PENDING` 持续 >15 分钟 >50 条；`FAILED` 中 `PERMANENT` >0 立即告警（任何毒丸都应人工介入）；`FAILED(TRANSIENT)` >0 持续 10 分钟；定时对账 mismatch 持续 >0 超过 1 个对账周期；`retrieval.fallback` 占 `kb_search` 比例突增。
- 日志只记录系列/文档 ID、状态、重试次数、异常类型/错误码与截断错误；不输出 ES 认证信息与完整文档内容。
- 回滚：`es-sync.enabled=false` 停止补偿与对账；已写入表保留不影响读取；回退旧代码时表无副作用，仍可按旧流程人工全量重建。FAQ 回滚同 4.6。

## 六、任务清单（分批交付）

> 估算为单人开发参考，不含联调等待。所有测试位于 `payroll-tests`；集成测试用 `@Tag("integration")` 并通过 `eval "$(./scripts/test-db-up.sh --env)"` 连 MySQL。**D9：批次 1 先交付，批次 2 以 A0 通过为前提。**

### 批次 1：ES 索引补偿（先交付）

| 阶段 | 任务 | 交付物 / 关键文件 | 验收 | 估算 |
| --- | --- | --- | --- | --- |
| P0-B1 | 严格 ES 方法、异常分型与外部版本实测 | `KbElasticsearchService` 新增 `indexDocumentStrict/deleteDocumentStrict/deleteSeriesStrict/currentIndexUuid` 与 `KbEsTransientException/KbEsPermanentException/KbEsStaleExecutionException`、错误分类器；旧写方法生产调用清零；**真实 ES 上验证 external version 删除/重建/tombstone 行为并记录决策与回退方案** | 单测：不可用、503/429、bulk item 错误、映射类错误、404、refresh 失败、version_conflict（==/大于 revision）语义；禁用 ES 时空操作；严格方法不再静默 return；集成测试在真实 ES 验证删除后重写 | 2d |
| P0-B2 | `V35` 同步表、事务边界、写路径接入与检索护栏 | `V35__kb_es_sync.sql`（规格原写 V36）；`KbEsSyncStore/Mapper/Models`；`KbIndexStateTx` 与 KB 写服务 `@Transactional` 改造；`TransactionRegistry` 登记 + `MappedStatementVerifier.EXPECTED_STATEMENTS` 同步；`markDirty` 接入 `KbIngestService`、`KbDocumentService.enable/disable/delete/deleteInternal/reparse`、`KbSeriesService.delete`、`KbTaskService`；`KbRetrievalService` 护栏与 `es_skipped_reason`/缓存语义复核 | 集成：DB 状态与同步行同事务（异常回滚两者一致）；enable/disable/delete/系列删除/入库失败在 ES 故障下入 PENDING；`async-ingest-enabled` 两态；护栏在 PENDING/PROCESSING/FAILED 与 revision 落后时走本地并给正确原因；`TransactionWhitelistTest`/`MapperXmlParseTest`/`MappedStatementVerifier` 通过 | 2.5d |
| P0-B3 | 补偿 Worker、`syncNow` 与状态机 | `KbEsSyncService`、`KbEsSyncWorker`、`KbEsSyncProperties`；租约认领/续期与 CAS；`JobLeases.runIfAcquired("kb.es-sync")`；重试/退避/永久失败/过期执行/清理 | 集成：租约过期重领；worker 与 `syncNow` 并发仅一个执行；revision CAS 不覆盖新状态；PERMANENT 不重试且不阻塞同批其它行，TRANSIENT 重试上限；global transient 不增 attempts；SERIES_STILL_ALIVE 处理；多节点租约单执行 | 2d |
| P0-B4 | 对账、运维接口与前端状态 | `KbEsSyncReconciler`、`KbEsSyncController`、`KbEsSyncAdminController`（`/api/kb/es-sync/overview`）、`JobLeases` 接入与调度配置；`OverviewTab`/`SeriesDetailView` 状态条与按钮、`kb/api/index.js` | 集成：模拟 ES 缺文档/多文档/计数不符/系列残留/索引 UUID 变化均能合理入队修复；活系列不触发系列级删除；游标限流生效；`PERMANENT` 不被对账重置；手动对账/重试审计；前端构建/单测与浏览器验收 | 2d |
| P0-B5 | 回归与文档回写 | 全量测试/构建；更新 `docs/kb-task-recovery.md`/运维说明（如何看 pending/failed 与毒丸、手动对账/回滚开关、告警项）；迁移发布说明（先跑 V35 再滚动应用） | 见第七节 DoD（批次 1 部分） | 0.5d |

### 批次 2：FAQ 高置信直出（A0 材料已落盘；owner 签字前仅保持 `mode=off`）

| 阶段 | 任务 | 交付物 / 关键文件 | 验收 | 估算 |
| --- | --- | --- | --- | --- |
| P0-A0 | 产品门禁（非代码） | 内容 owner 与维护流程；首批签字 FAQ 种子；FAQ 评测集（正例/近义/歧义/薪酬计算类负例）；`shadow` 基线采集口径 | owner 确认；评测集可重复执行；无门禁不进入 A1–A5 | 0.5d（含等 owner） |
| P0-A1 | 原始问题输入契约 | `KbSearchOrigin`（`payroll-common` agent 包）；`PayrollChatService` 每轮写入与清零、节点/团队/流程/图上下文复制；`KbQueryTools` 透传 `original_query` 与 `cacheKey` 扩展；预算键兼容 | 单测：有/无 origin、截断哨兵、缓存键区分原文、节点上下文复制覆盖全部 `RuntimeContext` 构造点；`QUERY_FALLBACK` 指标正确 | 1d |
| P0-A2 | FAQ 数据模型、管理接口与审计 | `V36__kb_faq.sql`（预留；`kb_faq` + `kb_faq_term`）；`KbFaqModels/Mapper/Store`、`KbFaqWriteService`（`@Transactional` 并登记 `TransactionRegistry`/`MappedStatementVerifier`）、`KbFaqService`、`KbFaqController`、DTO、权限与审计哈希 | 单测/集成：增删改查、问题与别名共享唯一键冲突 409、别名上限、日期校验、答案 2000 上限、乐观锁 409 带 `currentRevision`、权限拒绝、审计不落正文 | 1.5d |
| P0-A3 | FAQ 匹配与检索接入 | `KbFaqSettings`、`KbFaqMatcher`、`KbSkillService.search` 接入（off/shadow/on，输入按 4.1 取原始问题）、响应契约（`match_source`/`faq_matched`）、`KbCitationCollector`/`Citation` 扩展与快照完整保存、`KbQueryTools` 描述 | 验证精确/别名/模糊命中不调用 `embedQuery` 与 ES；低分/歧义/过期/不可读/过长/异常均回落原链路；`QUERY_FALLBACK` 标记正确；`shadow` 不改响应；快照引用落库可读；FAQ 引用不被低置信护栏误伤；指标与延迟统计 | 2d |
| P0-A4 | FAQ 前端管理与引用展示 | `frontend/src/kb/views/detail/FaqTab.vue`、`SeriesDetailView.vue` 页签接入、`kb/api/index.js`、引用卡片「FAQ 标准答案」标识 | 前端构建/单测通过；浏览器验收增删改停用、生效期、乐观锁冲突提示、引用显示 | 1d |
| P0-A5 | 阈值校准、灰度与文档回写 | 用评测集在 `shadow` 校准 `fuzzy-threshold`/margin/min-length；记录 KPI 基线与切 `on` 决策；全量测试与构建；文档回写 | 薪酬计算类问句零误直出；`QUERY_FALLBACK` 占比可接受；命中准确率达标后由 owner 签字切 `on`；DoD 见第七节 | 1d |

后续可选（P1/P2，不在本次实施承诺内）：FAQ CSV 导入导出与未命中问题池（需 PII 方案）、检索测试页叠加 FAQ 命中、ES 分块集合深度对账、FAQ 端到端免模型直出（D1-B）、按系列灰度 FAQ。

## 七、验收与 DoD

功能验收：

1. **原始问题契约**：`kb_search` 从 `KbSearchOrigin` 透传 `original_query`；模型改写 query 不影响 FAQ 匹配；无 origin 的调用标记 `QUERY_FALLBACK`；>500 字跳过 FAQ（`too_long`）；`cacheKey` 区分不同原文；所有节点/团队路径上下文可读到 origin 或有明确覆盖清单。
2. **FAQ 精确/别名**：命中后包络不变、`source_type=FAQ`、`match_source=ORIGINAL`、引用快照完整（答案≤2000 不截断）；mock 验证未调用嵌入与 ES；`top_k` 不影响只返回 1 条 FAQ。
3. **FAQ 保守性**：低于阈值、分差不足、短问句、跨库冲突、生效期外、停用、不可读系列均不直出且原检索结果与改动前一致（含薪酬计算类负例）；单库词条超上限记 `candidate_limit` 跳过模糊但精确/别名可用。
4. **FAQ 降级与治理**：FAQ 查询异常记录指标并正常返回 RAG；`mode=off` 零额外查询；`shadow` 响应与基线一致；管理接口权限/乐观锁/唯一键冲突/审计哈希正确且审计不落正文。
5. **ES 同事务登记**：DB 状态写与 `markDirty` 同事务，事务回滚时两者一致回滚；新 `@Transactional` 方法与 mapper 语句通过 `TransactionWhitelistTest`/`MapperXmlParseTest`/`MappedStatementVerifier`；无外部 ES 调用处于 DB 事务内。
6. **ES 严格写入/删除**：模拟 ES 不可用/503/429/bulk 错误/映射错误/刷新失败/404 覆盖入库、启用、停用、删除、系列删除、重解析开始；DB 状态立即正确，补偿行状态可查，恢复后 ES 内容与 MySQL 活跃分块一致；活系列删除不用 `delete_by_query`；external version 围栏阻止旧 revision 覆盖新状态。
7. **异常分型与毒丸**：`PERMANENT` 立即 FAILED 且不自动重试、不阻塞同批；`TRANSIENT(global)` 不增 attempts 且限频；`TRANSIENT(local)` 指数退避达上限置 FAILED；对账只重置 `TRANSIENT`；retry 接口可转出并写审计；总览接口可见毒丸分布与降级计数。
8. **检索护栏与 D10 口径**：存在 `PENDING/PROCESSING/FAILED` 或 `synced_revision < revision` 时该库走本地降级并在诊断给 `es_skipped_reason`，不会静默漏文档；同步完成后恢复 ES；外部残留（已删数据在 ES 暂存）在验收中按 D10 记录为可接受且被对账/告警覆盖。
9. **幂等、并发与重建**：重复执行同步结果一致；worker 崩溃后租约到期重领；worker 与 `syncNow` 并发仅一个执行；连续启停时旧 revision CAS 失败且 ES 版本冲突按 ==/> 正确处理；多实例仅一个执行；`index_uuid` 变化触发系列重写。
10. **对账粒度**：人工删 ES 文档、制造计数不符、制造活系列多出文档、制造系列残留、重建索引后，定时/手动对账按文档级/系列级正确修复；游标每轮不超过 `reconcile-max-series`；`es-enabled=false` 或 `es-sync.enabled=false` 时无补偿表写入与副作用。
11. **权限与回归**：FAQ、ES 同步接口权限矩阵符合 4.5/5.5；无权限用户无法读取/写入其它库 FAQ，诊断不泄露不可读库名称与内容；薪酬核算、路由、工具、写确认、知识库原召回路径既有测试全部通过。

DoD（命令口径与仓库现行一致，实施后执行并只报告实际结果）：

- 定向测试：`eval "$(./scripts/test-db-up.sh --env)"` 后执行 `mvn -o -pl payroll-tests -am test -Dtest='KbFaq*,KbEsSync*,KbRetrieval*,KbSkillInternalTest,KbDocumentEffectivityTest,TransactionWhitelistTest,MapperXmlParseTest,ArchitectureRulesTest' -Dsurefire.failIfNoSpecifiedTests=false`（按模块实际测试类名落位，不存在的通配自动忽略；`TransactionWhitelistTest`/`MapperXmlParseTest`/`ArchitectureRulesTest` 必须实际执行）。
- 全量测试：`mvn -o test`（含 ArchUnit 边界规则、事务白名单与 mapper 语句数校验）。
- 打包：`mvn -o -q -DskipTests package`。
- 前端：按仓库现有前端单测/构建脚本（`npm run build`、`npm run test`）执行并通过；FAQ 页签、引用展示、ES 同步状态条/总览需在 nginx 8880 真实页面验收，未验收项明确标注。
- 文档回写：迁移说明（批次 1 的 V35 先于滚动应用执行；批次 2 的 V36 随 FAQ 交付）、配置项、运维步骤（看 pending/failed/毒丸、手动对账/重试、告警阈值、回滚开关）写入对应文档。

## 八、PM / P7 评审回写映射（v0.1 → v0.2）

| 编号 | 评审发现（严重级） | v0.2 落点 |
| --- | --- | --- |
| P0-1 | FAQ 匹配输入取模型改写后的 query，无法保证"高置信"（模型改写可让同义问法丢失字面或误触发） | D1、4.1（`KbSearchOrigin`、`original_query`、501 哨兵、`match_source=QUERY_FALLBACK`、`cacheKey` 扩展）、验收 1 |
| P0-2 | 补偿并发与幂等缺陷：worker 与 `syncNow` 无共享租约、`markDirty` 覆盖在途执行、ES 侧无版本围栏、活系列 `delete_by_query` 会误删并发新分块 | D5、5.1 `markDirty` 语义、5.2 external version/显式按 ID 删除/`KbEsStaleExecutionException`、5.4 认领 SQL 与 CAS、故障矩阵、验收 6/9 |
| P0-3 | 失败未分型：整体不可用被当单文档失败耗尽重试，永久性映射错误无限重试成毒丸或阻塞批次 | D5、5.2 类型化异常、5.4 按类型失败处理与毒丸策略、5.5 对账不重置 PERMANENT、验收 7 |
| P0-4 | 事务边界与仓库硬约束缺失：`markDirty` 与 DB 状态未在同一事务、未考虑 `TransactionRegistry`/`TransactionWhitelistTest`/`MappedStatementVerifier`；沿用"H2 兼容性待验"过时口径 | 硬约束、5.1 `KbIndexStateTx` 与事务边界、6 中 P0-B2、验收 5、九.审计 |
| P1-1 | FAQ 问题与别名唯一键分裂（同库主问题与别名可撞车）；答案 5000 字与 `MAX_SNAPSHOT=2000` 导致快照截断、FAQ 原文与引用不一致 | D3、4.2 单表 `kb_faq_term(series_id, term_hash)` 唯一键、答案 2000 上限、4.4 快照完整保存、验收 2/4 |
| P1-2 | 检索护栏只看 `sync_status` 不够（已同步旧 revision/desired 漂移会误判可用）；"任何时刻不静默漏掉"承诺未区分外部删除残余窗口 | D10、5.1 `hasUnsynced` 含 `synced_revision < revision`、`es_skipped_reason` 与 `retrieval.fallback` 指标、验收 8 |
| P1-3 | 对账粒度与开销：活系列也用系列级删除、全量遍历无上限、索引重建后无法识别 | D6、5.5 文档级 vs 系列级删除、`reconcile-max-series` 游标、`index_uuid` 识别重建、`PERMANENT` 不自动重置、验收 10 |
| P1-4 | 缺少失败可见性与全局运维闭环：无全局总览、无告警阈值、永久失败无人工转出入口 | 5.5 `/api/kb/es-sync/overview`、`POST /retry`、5.7 指标与告警建议、前端状态条、验收 7 |
| P1-5 | 交付排序与产品门禁缺失：FAQ 无内容 owner/种子/评测集就开发；两条线混在一起交付拖延 ES 补偿 | D9、一节分批交付、六 批次 1/批次 2、P0-A0 门禁、4.6 KPI 基线、验收 4/11 |
| P1-6 | 可观测性细节缺失：FAQ 无法区分"原始问题缺失回落"与"真未命中"，缺少 KPI 基线；诊断与缓存键未覆盖新参数 | 4.1、4.4 `match_source`、4.6 指标与 KPI、4.1 `cacheKey`、验收 1/4 |
| P2-1 | 配置项命名/数量需与阈值校准项对应；审计不落正文；日志 PII 面控制 | 4.5 审计哈希、4.6 日志字段、5.7 日志字段 |
| P2-2 | 前端落位与验收需明确到具体视图与最小入口 | 5.5 前端最小可见入口、4.4 引用标识、DoD 前端验收 |
| P2-3 | 证据行号与环境口径需按当前未提交工作区复核 | 三 现状表全部行号复核、九.审计列出已核对与未验证项 |

## 九、可执行性审计（写文档时自检）

- **证据已核对（2026-12-16，当前未提交工作区）**：
  - `KbQueryTools.java:62-78` 为 `@Tool(name=KB_SEARCH)` 与 `query` 参数描述"检索问题，1 到 200 字"；`search()` 在 69–84 行；`execute()` 内部参数在 113–117 行、`cacheKey(value, requested, topKValue)` 在 120 行附近。
  - `PayrollChatService.java:670-678` 构造 `sessionContext`；799–817 行解析路由与写入 `KbSearchScope`；2165–2190 行 `executeFlowNode` 复制会话级上下文到节点 `RuntimeContext`；823–825 行每轮清理预算类上下文。
  - `KbCitationCollector.java:31` 定义 `MAX_SNAPSHOT = 2000`，168/273 行附近为截断逻辑。
  - `KbElasticsearchService.java:146-206` 为 `indexChunks`（`_id=chunk.id()` 约在 168–173 行、refresh 失败仅 warn 约 195–206 行）；218–229 行 `deleteDocument/deleteSeries` 在 `!available()` 时直接 return；394–409 行 `deleteByTerm` 非 2xx/IO 仅 warn。
  - KB 写服务当前无 `@Transactional`：`KbDocumentService` 的 `delete:395`、`reparse:413`、`disable:419`、`enable:432`、`deleteInternal:580`；`KbSeriesService.delete:305`；`KbIngestService.run:70`（状态更新 90/151/165/214/225/235/380，ES 要求 181–214，清理 360–368）；`KbTaskService.createIngest:77`（重解析/状态/恢复 91–122、206、266–365）。
  - 事务与持久层基线：`TransactionRegistry.java`（`payroll-tests/.../db/support/`）为唯一权威登记表（40 项含 L1/L2/migrated）；`TransactionWhitelistTest` 扫描 `@Transactional` 并与其比对；`MappedStatementVerifier.EXPECTED_STATEMENTS` 在 `payroll-common/.../db/support/MappedStatementVerifier.java:52`；`MapperXmlParseTest.java:43`；`payroll-common/agents.md` 明确运行时 MySQL-only、H2 已退役、Flyway 仅 `db/migration/common/`，当前最大 V34。
  - `JobLeases` 位于 `payroll-common/.../jobs/JobLeases.java`，可复用租约。
  - 所有行号以当前未提交工作区为准，实施时以函数名为准复核。
- **尚未验证 / 需实施时确认**：
  - FAQ 阈值 `0.86/0.04`、最短长度 6、`max-terms-per-series=2000` 为工程初值，必须按 P0-A0/A5 评测集校准，文档不预设其已验证。
  - ES external version 的删除语义（`version_type=external` 删除、tombstone `gc_deletes`、删除后更高/相同 revision 重写、tombstone 过期后旧 revision 复活风险、以及 `_version` 读取端点/字段口径）**未在真实 ES 验证**，列为 P0-B1 首项实测；不满足时按 5.2 回退方案（external version 仅用于索引 + 租约/心跳 + revision 复核）并记录决策。
  - 本地降级路径（`KbRetrievalService` 在 ES 不可用/护栏触发时的本地融合）现有测试覆盖情况未在本文验证，P0-B2 需补"有未同步行时 `engine=LOCAL` 且 `es_skipped_reason` 正确"回归测试，并确认 `esUsable` 的调用点全部覆盖（含关键词检索、诊断字段与缓存）。
  - `KbDocumentService`/`KbSeriesService`/`KbTaskService` 哪些方法可直接加 `@Transactional`、哪些存在自调用或嵌套事务需改由 `KbIndexStateTx` 组合，需在 P0-B2 按实际代理边界确认；新增 `TransactionRegistry` 条目数将超过 40，需同步更新 `registryHas40UniqueMethods` 类断言/测试（若存在计数断言）。
  - 新增 MyBatis 语句的准确数量需在实现后与 `MappedStatementVerifier.EXPECTED_STATEMENTS` 对齐，本文不预设数字。
  - FAQ 管理接口所需审计事件枚举值、`Permissions` 常量与 `@RequirePermission` 落点需按 `payroll-backend/agents.md` 与现有 `KbSeriesController` 模式实施时确认；写 API 的 `?revision=` 校验与 409 响应体（含 `currentRevision`）需沿用仓库现有实现范式。
  - 前端引用的视图/组件与样式位置（`frontend/src/kb/views/detail/`、`OverviewTab.vue`、引用卡片组件）需在实施时按现状落位，本文只约定入口与验收。
  - 未实施、未运行任何新增测试、未提交 git；本文仅为方案与任务清单。

## 十、批次 1 实施回写与验证记录（2026-12-16）

> 批次 1（P0-B1…P0-B5）已实施；批次 2（FAQ，A0 门禁阻塞）未开始。以下只记录实际执行并观察到的结果，未验证项单列。

### 10.1 交付清单

| 任务 | 实际交付 | 与规格差异 |
| --- | --- | --- |
| P0-B1 | `KbElasticsearchService` 严格写/删方法（bulk external version、按 ID 删除、活系列禁 `delete_by_query`）+ `KbEsTransientException(code, global)`、`KbEsPermanentException(code)` / `(code, Throwable)`、`KbEsStaleExecutionException(code)` + `KbEsErrorClassifier`；旧写方法已删除 | 无；真实 ES 语义实测见 10.3 |
| P0-B2 | `V35__kb_es_sync.sql`；`KbEsSyncStore`/mapper/models/`KbEsSyncSettings`；`KbIndexStateTx` 与写路径 `markDirty` 同事务接入；提交后 `syncNow`；`KbRetrievalService` 护栏（`esUsable`、`es_skipped_reason=ES_DISABLED/ES_UNAVAILABLE/ES_SYNC_PENDING`、指标 `payroll.kb.es.retrieval.fallback`、完全本地兜底）；`MappedStatementVerifier` 366/128/494；`TransactionRegistry` 54 条 | 迁移编号用 V35（V36 留给 FAQ）；时间列统一 `TIMESTAMP(3)` + `DEFAULT CURRENT_TIMESTAMP(3)`，`KbEsSyncStore` 所有 `Instant` 入参毫秒截断（避免 MySQL 小数秒舍入导致 `next_retry_at <= now` 不到期） |
| P0-B3 | `KbEsSyncService` + `KbEsSyncWorker` + `JobLeases.runIfAcquired("kb.es-sync", …)`；`KbConfiguration` 调度（`kbEsSyncScheduler` 单线程固定延迟 + reconcile runner，租约 `kb.es-reconcile`）；§5.4 状态机；指标 `payroll.kb.es.sync`（state/outcome/failure_type）、gauge `pending`/`failed`、timer `duration` | 无 |
| P0-B4 | `KbEsSyncReconciler`（mismatch：uuid/extra/missing/count/series_stale）；`KbEsSyncController`（`/api/kb/series/{seriesId}/es-sync`：GET summary 需 READER；POST reconcile 需 ADMIN 审计 `kb.es.reconcile`；POST retry 需 EDITOR+ 审计 `kb.es.retry`）；`KbEsSyncAdminController`（`GET /api/kb/es-sync/overview` 仅 platformAdmin，含 `failure_samples`）；前端 `OverviewTab.vue` ES 同步面板与 `kb/api/index.js` 的 `esSyncApi` | `/overview` 仅平台管理员；前端修复模板 `v-if` 误用导入函数 `canAdmin`（恒真，导致 READER 可见管理按钮）改为 computed `canManage` |
| P0-B5 | 定向/全量测试、打包、前端单测与构建、文档回写（本规格、`docs/kb-task-recovery.md` 新增 ES 索引补偿运维章节），并同步迁移计数测试（`SchemaMigrationTest` 版本 34/表 59，`MigrationRecoveryTest` 纳入 V35 回退与补记） | nginx 8880 真实页面验收未完成，见 10.4 |

### 10.2 自动化验证

- 后端定向（新增/受影响测试类）：`KbEsErrorClassifierTest`、`KbElasticsearchStrictTest`、`KbEsSyncStateMachineTest`(17)、`KbEsSyncReconcilerTest`(7)、`KbEsSyncOpsTest`(4)、`KbRetrievalEsGuardTest`(4)、`KbEsSyncWebTest`(1)、`TransactionWhitelistTest`、`MapperXmlParseTest`、`MapperSqlGuardTest`、`ArchitectureRulesTest`、`SchemaMigrationTest`(3)、`MigrationRecoveryTest`(2) 均通过。
- 全量后端 `mvn -o test`：**BUILD SUCCESS，1980 tests / 0 failures / 0 errors / 9 skipped**（见 10.5）。
- 打包：`mvn -o -q -DskipTests package` 通过（退出码 0）。
- 前端：`npm run test` 10 个测试文件 / 68 用例全部通过；`npm run build` 成功（存在既有 chunk >500kB 警告）。

### 10.3 真实 ES external version / tombstone 实测

环境：本机 Docker ES **7.17.28**（`http://127.0.0.1:9200`），使用临时索引 `kb-es-verify-*`，验证后已删除（确认无残留）。未触碰既有业务索引。

| 场景 | 观察结果 |
| --- | --- |
| 新文档以 `version=5&version_type=external` 写入 | 201，`_version=5`，`result=created` |
| 已存在 v5 再写 v4 / v5（过期或相等） | 409 `version_conflict_engine_exception` |
| 以 v6 写入 | 200，`_version=6`，`result=updated` |
| 以 `version=7&version_type=external` 删除 | 200，`_version=7`，`result=deleted` |
| 重复以 v7 / 更低 v6 删除 | 409 `version_conflict_engine_exception` |
| 删除（tombstone v7）后以 v6 / v7 重写 | 409，旧版本无法复活 |
| 删除后以 v8 重写（tombstone 未过期） | 201，`result=created`，`_version=8` |
| 删除不存在 id（v1 external） | HTTP 404 `result=not_found`，但仍落 tombstone（随后同版本/低版本删除 409） |
| 不存在文档 external DELETE 经 bulk | 项返回 404，`KbElasticsearchService.postBulkStrict` 已把 delete 404 视为成功 |
| 已删除文档 `GET _doc/{id}` | 404 `found=false`，响应**不含** `_version` |
| `_bulk` 混合 index/delete external | 每项独立判定；先 delete v5 再 index v4 的项返回 409，其余项正常 |
| bulk 写入后 `GET` | 命中时响应含 `_version` 与 `_source` |

对实现的含义（已核对 `KbElasticsearchService`）：`handleVersionConflict` 在 409 后 `GET` 文档；命中且 `_version == revision` 视为幂等成功、`> revision` 抛 `KbEsStaleExecutionException`、`< revision` 抛瞬时异常；`GET` 404（含 tombstone 造成的冲突）按文档不存在忽略冲突——此时 ES 已用 409 阻止旧版本覆盖，且补偿表 revision CAS 会阻止旧执行标记 `SYNCED`。ES 7.17 不暴露已删除文档的 `_version`，因此 tombstone 冲突无法区分 `==` 与 `>`，仅能依赖上述两层保护；这是已记录的已知边界，不需要启用 §5.2 的回退方案（external version 删除与 tombstone 语义均满足要求）。

### 10.4 未验证 / 未完成项

- **nginx 8880 真实页面验收未完成**：本机运行中的 Web 8080 为旧构建（IDEA debug 进程，未加载本次代码），`GET /api/kb/es-sync/overview` 与 `/api/kb/series/1/es-sync/summary`（直连与经 8880）均返回 404；未重启该进程/未改动本地 dev 库，故 ES 同步面板与总览的真实页面展示未做浏览器验收。已以 `KbEsSyncWebTest` + 前端 vitest（68 例，含权限/毒丸/按钮禁用/开关关闭用例）+ `npm run build` 覆盖。
- 应用代码对本机真实 ES 的端到端写入（经 `KbEsSyncWorker` 实际写入业务索引）未运行；external version/tombstone 语义仅通过上表 REST 实测与 stub 单测验证。
- 多实例并发、worker 崩溃租约续期等仅在单测/集成测试中验证，未做真机多实例演练。

### 10.5 全量测试最终结果

- 第一次 `mvn -o test`：1980 tests / 3 failures / 1 error / 9 skipped，失败仅来自未随 V35 更新的迁移计数断言（`SchemaMigrationTest` 期望版本 33、表 57/58 计数，`MigrationRecoveryTest` 未把 V35 纳入回退与补记）。
- 修正两处测试断言（`SchemaMigrationTest`：`LATEST_VERSION_COUNT=34`、`EXPECTED_TABLE_COUNT=59` 并新增 `kb_es_sync` 表与列断言；`MigrationRecoveryTest`：回退集加入 `'35'`、清理 `kb_es_sync` 表、断言 V35 补记）后重跑：`SchemaMigrationTest` 3/3、`MigrationRecoveryTest` 2/2 通过；再次全量 `mvn -o test` **BUILD SUCCESS，1980 tests / 0 failures / 0 errors / 9 skipped**。
- 打包 `mvn -o -q -DskipTests package` 退出码 0；前端 `npm run test` 68/68、`npm run build` 通过。

## 十一、批次 2 实施回写与验证记录（2026-12-16）

> 批次 2（P0-A0…P0-A5）代码与文档已交付，`payroll.kb.faq.mode` 默认仍为 `off`。A0 owner 签字与首批种子内容确认尚未取得，因此 `shadow`/`on` 均未开启，切流前必须先完成 A0 签字与 shadow 观测。以下只记录实际执行并观察到的结果，未验证项单列。

### 11.1 交付清单

| 任务 | 实际交付 | 说明 / 与规格差异 |
| --- | --- | --- |
| P0-A0 | `docs/kb-faq-gate-a0.md`（owner 与维护流程、变更/停用/巡检/回滚、8 条种子草案、shadow 采集口径与切 `on` 门槛、门禁清单）；`payroll-tests/src/test/resources/kb-faq/faq-eval-cases.json`（14 条 FAQ / 26 用例，含 9 条薪酬计算类负例）；`scripts/kb-faq-eval.mjs`（离线可重复评测） | owner 姓名/签字、种子答案核对均标注"待确认"；生产 `mode=off` |
| P0-A1 | `KbSearchOrigin`；`PayrollChatService` 每轮写入/清理并复制到流程与节点上下文；`KbQueryTools` 透传 `original_query`（trim、>500 截断为 501 哨兵）、`cacheKey` 纳入原文 | 本地工具调试或未提供 origin 时不传 `original_query`，检索层按 `QUERY_FALLBACK` 记指标 |
| P0-A2 | `V36__kb_faq.sql`（`kb_faq` + `kb_faq_term` + `uk_kb_faq_term` 联合唯一键）；`KbFaqMapper.java`/`KbFaqMapper.xml`（15 条语句已登记 `MappedStatementVerifier`）；`KbFaqStore`、`KbFaqWriteService`（`@Transactional` create/update/delete 已登记 `TransactionRegistry` A2）、`KbFaqService`、`KbFaqController`、`KbFaqSettings`、`KbFaqTermConflictException`；审计 `kb.faq.create/update/delete` 仅记哈希/长度/数量，不落正文；`V36` 已纳入 `SchemaMigrationTest`（35 个版本、61 张表）与 `MigrationRecoveryTest` 回退补记 | 删除为物理删除（事务内删词条再删 FAQ）；同系列重复词条 DB 唯一键冲突在事务内转 409 并回滚；接口沿用 `requireRead`/`requireMaintain`，不新增权限码 |
| P0-A3 | `KbFaqMatcher`（NFKC/小写/空白折叠/去首尾 P* 标点、SHA-256、二元组 Dice）；`KbSkillService` 在权限解析后、embedding 前按 off/shadow/on 匹配，精确/别名/模糊/歧义/候选上限/过长/异常全回落 RAG；`kb_search` 兼容扩展（`faq_matched`/`match_source`/`source_type=FAQ`/诊断）；`KbCitationCollector` 支持 `faq_id` 与完整答案快照；指标 `payroll.kb.faq.match`、`payroll.kb.faq.latency` | FAQ 层异常捕获后记 `result=error` 并回落；权限拒绝先于 FAQ；`off` 模式不查 FAQ 表 |
| P0-A4 | 前端 `FaqTab.vue`（列表/关键词与状态筛选/新建/编辑/停用/删除/409 刷新/READER 隐藏写操作）、`SeriesDetailView.vue` 接入 FAQ 页签、`kb/api/index.js` `faqApi`；引用展示抽取 `utils/citations.js`（FAQ 标识「FAQ 标准答案」、key、元信息），`ChatView.vue` 适配、`styles.css` `.citation-faq-badge` | 前端单测 `kb-faq.test.js`(12)、`kb-faq-api.test.js`(5) 覆盖 |
| P0-A5 | 定向/全量测试、打包、前端测试/构建、阈值扫描、文档回写（本节与 `docs/kb-task-recovery.md` FAQ 运维章节） | nginx 8880 真实页面验收未完成，见 11.4 |

### 11.2 自动化验证

- 后端定向（`eval "$(./scripts/test-db-up.sh --env)"` 后 `mvn -o -pl payroll-tests -am test -Dtest='KbFaq*,KbEsSync*,KbRetrieval*,KbSkillInternalTest,KbDocumentEffectivityTest,TransactionWhitelistTest,MapperXmlParseTest,ArchitectureRulesTest' -Dsurefire.failIfNoSpecifiedTests=false` 及 FAQ 新增用例）：96 tests / 0 failures / 0 errors / BUILD SUCCESS（含 `KbFaqMatcherTest` 3、`KbFaqServiceTest` 10、`KbSkillServiceFaqTest` 7、`KbFaqWebTest` 1、`KbQueryToolsTest` 15、`KbEsSync*`、`KbRetrieval*`、`TransactionWhitelistTest`、`MapperXmlParseTest`、`SchemaMigrationTest` 3、`MigrationRecoveryTest` 2）。
- 全量后端 `mvn -o test`：**BUILD SUCCESS，2004 tests / 0 failures / 0 errors / 9 skipped**（见 11.5）。
- 打包：`mvn -o -q -DskipTests package` 退出码 0。
- 前端：`npm run test` 12 个测试文件 / 85 用例全部通过；`npm run build` 成功（存在既有 chunk >500kB 警告）。
- 离线评测：`node scripts/kb-faq-eval.mjs` → `passed=26 failed=0`，命中分布 `{"exact":3,"alias":3,"fuzzy":3,"ambiguous":2,"miss":15}`，薪酬计算类负例 9 题 0 直出。

### 11.3 阈值校准扫描（离线评测集，默认 margin=0.04、minLength=6）

| `fuzzy-threshold` | 结果 | 观察 |
| --- | --- | --- |
| 0.92 | 24/26，2 失败 | FZ-01（0.909）与 AM-02（0.9167）合法模糊命中被阈值挡掉，过严 |
| 0.90 | 26/26 | 仍能命中全部合法模糊用例 |
| **0.86（默认）** | **26/26** | 正例全通过；各阈值下薪酬计算类负例均 0 直出 |
| 0.82 | 25/26，1 失败 | BD-03（0.8333）误命中 FAQ 1，过松 |

结论：默认 `0.86` 在当前合成评测集上处于可用区间（0.83–0.90 内正例全过且负例零直出），但真实业务分布尚未采集，`shadow` 阶段需按 `QUERY_FALLBACK` 占比与误命中样本复核后再决定是否调整及切 `on`。

### 11.4 未验证 / 未完成项

- **A0 门禁未完成**：`docs/kb-faq-gate-a0.md` 中 owner 角色/姓名、签字、8 条种子 FAQ 答案内容均为"待确认"；未取得 owner 签字，`shadow`/`on` 未开启，生产与本地默认均为 `off`。
- **shadow 实测未做**：未在真实流量或金标/薪酬问题集上跑 `shadow`，因此 `QUERY_FALLBACK` 占比、真实命中率、延迟与嵌入/ES 调用下降幅度、FAQ 评测集阈值在真实分布上的表现均无实测数据；离线评测集为合成语料。
- **nginx 8880 真实页面验收未完成**：`GET /` 返回 200，但 `GET /api/kb/series/1/faqs` 直连 8080 与经 8880 均返回 404（本机运行中的后端为旧构建，未加载本次未提交代码），未重启该进程/未改动本地 dev 库，故 FAQ 页签增删改停用/乐观锁提示/引用「FAQ 标准答案」标识的真实页面展示未做浏览器验收。已以前端 vitest（85 例，含 `FaqTab` 列表/筛选/新建校验/编辑 409/停用/删除确认/READER 隐藏写操作与引用 helper）与 `npm run build` 覆盖。
- 本地 dev MySQL 未手工应用 V36 迁移；迁移仅在测试 schema（`SchemaMigrationTest`/`MigrationRecoveryTest`/`KbFaqWebTest`）中验证。生产发布需先执行 `V36__kb_faq.sql` 再滚动应用。
- `mode=on` 的真实模型链路（FAQ 命中不经 embed/ES 并由模型按 `content` 作答、引用落库后前端展示）仅通过 `KbSkillServiceFaqTest` mock 验证，未做本机端到端对话验收。

### 11.5 全量测试最终结果

- 第一次全量 `mvn -o test`：2004 tests / 1 failure / 0 errors / 9 skipped，唯一失败为 `KbQueryToolsTest.passesOriginalQueryAndIncludesItInCacheKey`（测试在第二次调用后断言 `lastArgs.original_query` 等于第一次原文，属测试断言顺序错误；实现按预期透传两次原文）。
- 修正该测试（第一次调用后断言 trim 后的原文，第二次调用后断言第二次原文并校验调用次数 2）后单独重跑 `KbQueryToolsTest` 15/15 通过。
- 再次全量 `mvn -o test`：**BUILD SUCCESS，2004 tests / 0 failures / 0 errors / 9 skipped**（耗时 17:26）。
- 打包 `mvn -o -q -DskipTests package` 退出码 0；前端 `npm run test` 12 文件/85 用例通过、`npm run build` 通过。
