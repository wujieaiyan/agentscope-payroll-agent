# 知识库入库任务启动恢复与重试上限

入库任务（`kb_ingest_task`）属于进程内异步任务：行先落库、再提交到 `kbIngestExecutor`。服务重启后残留的 `QUEUED / RUNNING / CANCELING` 任务以前只能靠人工在任务面板逐个重试；同一条任务链也没有重试次数上限。本文记录 2026-11-20 落地的启动恢复与上限规则。

## 启动恢复

Web 节点启动时由 `KbConfiguration.kbTaskRecoveryRunner` 调用 `KbTaskService.recoverInterrupted()`，按文档分组收敛：

| 任务状态 | 恢复动作 | 文档状态 |
| --- | --- | --- |
| `QUEUED` | 原任务重新提交执行器 | `PENDING` |
| `RUNNING` | 原任务置 `FAILED / SERVICE_RESTART`，清理未完成的分块与 ES 索引；未达上限时新建后续任务（`retry_of_task_id` 指向原任务，`retry_count + 1`）并提交 | `PENDING`；达到上限则 `FAILED / RECOVERY_EXHAUSTED` |
| `CANCELING` | 直接置 `CANCELED`，清理未完成的分块与 ES 索引 | `PENDING`（附「入库任务已取消」） |
| 同一文档多条活动任务 | 只保留任务号最大的一条，其余置 `FAILED / DUPLICATE_TASK` | 按保留任务继续处理 |
| 缺少 `document_id` 或文档已删除 | 置 `FAILED / DOCUMENT_MISSING` | 不变 |

恢复完成后按涉及的系列刷新文档/分块计数；有变更时写一条 `kb.task.recover` 审计并记录汇总日志。

清理分块与索引用于消除中断遗留的残留数据（分块计数会统计全部未删除文档的分块）。QUEUED 任务没有写入过产物，不触发清理。

## 重试上限

- 配置项 `payroll.kb.task-max-retries`（环境变量 `PAYROLL_KB_TASK_MAX_RETRIES`，默认 `3`），按任务链计次：初始任务 `retry_count = 0`，每次自动或手动重试加 1。
- 手动重试（`POST /api/kb/series/{seriesId}/tasks/{taskId}/retry`）在 `retry_count >= 上限` 时直接拒绝，提示排查原因后重新导入。
- 自动恢复同样受上限约束；达到上限后文档落 `FAILED / RECOVERY_EXHAUSTED`，不再新建任务。

## 开关

- `payroll.kb.recovery-enabled`（`PAYROLL_KB_RECOVERY_ENABLED`，默认 `true`）。关闭后遗留任务保持原状，由人工在任务面板处理。

## 代码位置

- 恢复与上限：`payroll-backend/src/main/java/io/agentscope/examples/payroll/kb/KbTaskService.java`
- 启动钩子：`payroll-backend/src/main/java/io/agentscope/examples/payroll/kb/KbConfiguration.java`
- 活动任务查询：`payroll-backend/src/main/java/io/agentscope/examples/payroll/kb/KbTaskStore.java`
- 产物清理复用：`payroll-backend/src/main/java/io/agentscope/examples/payroll/kb/KbIngestService.java`
- 测试：`payroll-tests/src/test/java/io/agentscope/examples/payroll/kb/KbTaskRecoveryTest.java`

## ES 索引同步补偿与运维（批次 1，V35__kb_es_sync.sql）

`kb_es_sync` 记录 `(series_id, document_id)` 的期望状态、`revision`、重试与租约信息；MySQL 是唯一真值，ES 为派生索引。写路径在 DB 事务内 `markDirty`，提交后 `syncNow`；存在未同步行时该库检索自动降级本地并暴露 `es_skipped_reason`（`ES_DISABLED` / `ES_UNAVAILABLE` / `ES_SYNC_PENDING`）。设计见 `docs/kb-faq-es-compensation-spec.md` §5。

### 查看待同步 / 失败 / 毒丸

- 管理台：知识库详情 → 概览 →「索引同步」面板（`frontend/src/kb/views/detail/OverviewTab.vue`），展示待同步（PENDING+PROCESSING）、同步失败（PERMANENT/TRANSIENT）、最近同步/对账时间、ES 状态、失败明细与平台级总览；只读角色仅可查看，不显示运维按钮。
- 系列级接口：`GET /api/kb/series/{seriesId}/es-sync/summary`（需该库 `READER`）；返回 `pending`、`failed`、`failed_by_type`、`status_counts`、`last_synced_at`、`last_reconcile_at`、`failures`（错误截断 200 字符）。
- 全局总览接口：`GET /api/kb/es-sync/overview`（仅平台管理员）；返回全局状态计数、失败类型分布、`top_failing_series`、`retrieval_fallback`（ES_DISABLED/ES_UNAVAILABLE/ES_SYNC_PENDING 计数）、`last_reconcile_at`/`reconcile_cursor` 与 `failure_samples`。
- 直接查表：`SELECT sync_status, failure_type, COUNT(*) FROM kb_es_sync GROUP BY sync_status, failure_type;`。`PERMANENT` 即毒丸，需人工修复源文档/映射后再重试。

### 手动对账与失败重试

- 手动对账：`POST /api/kb/series/{seriesId}/es-sync/reconcile`，需该库 `ADMIN`，写审计 `kb.es.reconcile`；对单系列比对 MySQL 有效分块与 ES 聚合，按文档级/系列级登记修复。
- 失败重试：`POST /api/kb/series/{seriesId}/es-sync/retry`，需该库 `EDITOR` 及以上（`requireMaintain`），写审计 `kb.es.retry`；将该系列 `FAILED` 行（含 `PERMANENT`）重置为 `PENDING`、`attempts=0` 并清空失败类型。
- `PERMANENT`（映射/参数/向量类错误）不会自动重试，也不会被定时对账重置；`TRANSIENT` 自动退避重试，达到 `max-attempts` 置 FAILED(TRANSIENT)，超过 `failed-retry-minutes` 后再入队。

### 告警建议

- `PENDING` 持续 >15 分钟且 >50 条；
- `FAILED` 中 `PERMANENT` >0 立即告警；
- `FAILED(TRANSIENT)` >0 持续 10 分钟；
- `payroll.kb.es.reconcile.mismatch`（tag `kind=missing|extra|count|uuid|series_stale`）持续 >0 超过 1 个对账周期；
- `payroll.kb.es.retrieval.fallback`（tag `reason`）占 `kb_search` 调用量比例突增。

指标：`payroll.kb.es.sync`（counter，tag `state=upsert|delete`、`outcome=success|failure|stale`、`failure_type=transient_local|transient_global|permanent|none`）；`payroll.kb.es.sync.pending`（gauge）；`payroll.kb.es.sync.failed`（gauge，tag `failure_type=permanent|transient`）；`payroll.kb.es.sync.duration`（timer，tag `state`）；`payroll.kb.es.reconcile.mismatch`；`payroll.kb.es.retrieval.fallback`。

### 回滚开关与配置

- 回滚：设置 `PAYROLL_KB_ES_SYNC_ENABLED=false`（`payroll.kb.es-sync.enabled=false`）后不写同步表，worker 与定时对账调度跳过；已写入的 `kb_es_sync` 行保留但不影响读取；回退旧代码时表无副作用，仍可按旧流程人工全量重建。
- `payroll.kb.es-sync.async-ingest-enabled`（默认 `false`）：首版保持入库 ES 失败 fail-fast，补偿链路验收后再决定是否打开。
- 其余配置与默认值见 `docs/kb-faq-es-compensation-spec.md` §5.7（`poll-interval-seconds=15`、`batch-size=20`、`lease-seconds=60`、`max-attempts=8`、`retry-base-seconds=30`、`retry-max-seconds=1800`、`reconcile-interval-minutes=10`、`reconcile-max-series=200`、`failed-retry-minutes=60`、`synced-retention-days=7`）。
- 迁移发布：先执行 `V35__kb_es_sync.sql` 再滚动应用；批次 1 的 V35 为 ES 补偿表，FAQ 批次 2 预留 V36。

### 代码与测试位置

- 严格 ES 写方法/异常/分类：`payroll-backend/src/main/java/io/agentscope/examples/payroll/kb/KbElasticsearchService.java`、`KbEsTransientException.java`、`KbEsPermanentException.java`、`KbEsStaleExecutionException.java`、`KbEsErrorClassifier.java`
- 同步状态与 worker：`KbEsSyncStore.java`、`payroll-backend/src/main/resources/mapper/kb/KbEsSyncMapper.xml`、`KbEsSyncService.java`、`KbEsSyncWorker.java`、`KbEsSyncSettings.java`
- 事务登记与写路径：`KbIndexStateTx.java`（已登记 `TransactionRegistry`）
- 对账与运维接口：`KbEsSyncReconciler.java`、`KbEsSyncOpsService.java`、`KbEsSyncController.java`、`KbEsSyncAdminController.java`
- 检索护栏：`KbRetrievalService.java`（`esUsable` / `es_skipped_reason` / `payroll.kb.es.retrieval.fallback`）
- 前端：`frontend/src/kb/views/detail/OverviewTab.vue`、`frontend/src/kb/api/index.js`
- 测试：`payroll-tests/src/test/java/io/agentscope/examples/payroll/kb/KbEsErrorClassifierTest.java`、`KbElasticsearchStrictTest.java`、`KbEsSyncStateMachineTest.java`、`KbEsSyncReconcilerTest.java`、`KbEsSyncOpsTest.java`、`KbRetrievalEsGuardTest.java`，`payroll-tests/src/test/java/io/agentscope/examples/payroll/KbEsSyncWebTest.java`；前端 `frontend/tests/unit/kb-es-sync.test.js`、`kb-es-api.test.js`

## FAQ 高置信直出与运维（批次 2，V36__kb_faq.sql）

`kb_faq`（问题/标准答案/状态/生效期/`revision`）与 `kb_faq_term`（问题与别名词条，`uk_kb_faq_term(series_id, term_hash)` 联合唯一）构成 FAQ 层；仅在知识库检索权限解析之后、embedding 之前命中有效 FAQ 时直出标准答案，未命中/歧义/过期/异常全部回落原 RAG。设计见 `docs/kb-faq-es-compensation-spec.md` §4。

### 内容维护

- 管理台：知识库详情 →「FAQ」页签（`frontend/src/kb/views/detail/FaqTab.vue`）；拥有该库读权限可查看，维护权限（`requireMaintain`）可新建/编辑/停用启用/删除。跨系列访问按不存在处理。
- 字段校验：问题 1–500 字、答案 1–2000 字（与引用快照上限一致）、别名 ≤10 条且各 ≤500 字、别名与问题规范化后非空且同系列唯一、生效期起止顺序合法；跨系列允许同问，匹配时按歧义回落 RAG。
- 乐观锁：编辑与删除必须携带当前 `?revision=`；版本不匹配返回 409 且响应含 `currentRevision`，刷新后重试。系列内重复词条同样返回 409（不泄露其他库内容）。
- 删除为物理删除 FAQ 与词条（同一事务）；历史消息中的 FAQ 引用使用快照渲染，不依赖 FAQ 行存活。
- 审计：`kb.faq.create` / `kb.faq.update` / `kb.faq.delete`，对象 `kb_faq`；只记录 `faq_id`、系列、状态、别名数量、`revision`、问题/答案哈希与答案长度，**不落问题与答案正文**。
- 内容门禁（P0-A0）：`docs/kb-faq-gate-a0.md` 约定维护 owner、种子 FAQ、变更/停用/巡检流程、评测集与 `shadow` 验收门槛。**owner 签字与首批种子核对仍待确认，生产 `mode` 保持 `off`。**

### 灰度、指标与回滚

- 配置（`application-common.yml` `payroll.kb.faq.*`）：
  - `mode`（`PAYROLL_KB_FAQ_MODE`，默认 `off`）：`off` / `shadow` / `on`。`shadow` 计算匹配并记录指标/诊断但不改变响应；`on` 命中时直出 FAQ。
  - `fuzzy-threshold`（默认 `0.86`）、`ambiguity-margin`（默认 `0.04`）、`fuzzy-min-length`（默认 `6`）、`max-terms-per-series`（`PAYROLL_KB_FAQ_MAX_TERMS`，默认 `2000`）。
- 灰度步骤：先保持 `off` 上线并核对迁移与管理页签 → 切 `shadow`，用金标/薪酬问题集与 FAQ 评测集观察命中率、`QUERY_FALLBACK` 占比、薪酬计算类零直出、延迟与嵌入/ES 调用下降 → owner 签字后切 `on`。`QUERY_FALLBACK` 比例过高说明原始问题上下文未贯通，不得切 `on`。
- 指标：`payroll.kb.faq.match`（counter，tag `mode`、`result=exact|alias|fuzzy|miss|ambiguous|candidate_limit|too_long|error`、`match_source=ORIGINAL|QUERY_FALLBACK`）；`payroll.kb.faq.latency`（timer）。日志只打 `series_id/faq_id/match_type/score/match_source/result`，不记录原始问题正文。
- 回滚：设置 `PAYROLL_KB_FAQ_MODE=off` 即恢复原检索链路；已产生的 FAQ 引用为历史快照，不受回滚影响。
- 离线评测：`node scripts/kb-faq-eval.mjs`（默认读取 `payroll-tests/src/test/resources/kb-faq/faq-eval-cases.json`，支持 `--threshold/--margin/--min-length/--as-of/--json`）；种子与评测集口径见 `docs/kb-faq-gate-a0.md`。
- 日志/权限：匹配层不输出问题原文；`GET /api/kb/series/{seriesId}/faqs` 需该库读权限，`POST/PUT/DELETE` 需维护权限；缺失 `original_query` 时以检索 query 兜底并打点 `QUERY_FALLBACK`。

### 代码与测试位置

- 迁移：`payroll-common/src/main/resources/db/migration/common/V36__kb_faq.sql`（V35 为批次 1 ES 补偿表；V36 随批次 2 FAQ 交付，当前迁移总数 35、业务表 61）
- 输入契约与工具：`payroll-common/src/main/java/io/agentscope/examples/payroll/agent/KbSearchOrigin.java`、`KbQueryTools.java`；`payroll-backend/src/main/java/io/agentscope/examples/payroll/service/PayrollChatService.java`（每轮写入/清理并复制到节点上下文）
- 数据与管理接口：`payroll-backend/src/main/java/io/agentscope/examples/payroll/kb/KbFaqWriteService.java`、`KbFaqService.java`、`KbFaqController.java`、`KbFaqStore.java`、`KbFaqSettings.java`、`KbFaqTermConflictException.java`、`KbFaqMatcher.java`、`payroll-backend/src/main/java/io/agentscope/examples/payroll/db/mapper/KbFaqMapper.java`、`payroll-backend/src/main/resources/mapper/kb/KbFaqMapper.xml`（新增 MyBatis 语句与 `TransactionRegistry` 均已登记）
- 检索接入与引用：`payroll-backend/src/main/java/io/agentscope/examples/payroll/kb/KbSkillService.java`、`KbCitationCollector.java`
- 前端：`frontend/src/kb/views/detail/FaqTab.vue`、`frontend/src/kb/views/SeriesDetailView.vue`、`frontend/src/kb/api/index.js`、`frontend/src/views/ChatView.vue`、`frontend/src/utils/citations.js`、`frontend/src/styles.css`
- 测试：`payroll-tests/src/test/java/io/agentscope/examples/payroll/kb/KbFaqMatcherTest.java`、`KbFaqServiceTest.java`、`KbSkillServiceFaqTest.java`，`payroll-tests/src/test/java/io/agentscope/examples/payroll/agent/KbQueryToolsTest.java`，`payroll-tests/src/test/java/io/agentscope/examples/payroll/KbFaqWebTest.java`；前端 `frontend/tests/unit/kb-faq.test.js`、`kb-faq-api.test.js`
- 门禁与评测：`docs/kb-faq-gate-a0.md`、`payroll-tests/src/test/resources/kb-faq/faq-eval-cases.json`、`scripts/kb-faq-eval.mjs`
