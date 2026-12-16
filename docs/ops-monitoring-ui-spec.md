# 运行监控可视化界面设计

- 版本：v0.2
- 日期：2026-12-12
- 状态：R1–R3 已实施（D1–D10 按推荐落地）；实现差异与验证结果见 §12
- 背景：Prometheus 已在外部采集本项目指标，但目前只能在 Prometheus/Grafana 里查；管理台缺少面向业务与值班同学的「一屏看懂」入口。

## 1. 目标与非目标

### 1.1 目标

1. 在现有管理台治理工作台内新增「运行监控」页，消费已有 Prometheus 数据。
2. 覆盖对话主链路、SSE 推送、模型调用、执行器与配额、存储与后台任务、实例健康六类信号。
3. 指标口径与代码里的 Micrometer 指标一一对应，不另造数据；页面只做聚合、切片与展示。
4. Prometheus 不可用、无数据、保留期不足时页面可解释地降级，不影响管理台其他功能。
5. 新增接口遵守权限四件套中的适用部分（见 §8），并给出可执行测试。

### 1.2 非目标（本期不做）

- 不做告警规则编辑、静默、值班排班；告警仍在外部 Alertmanager。
- 不做日志检索、Trace 查询、链路拓扑；已有 OTel 与审计页各自承担。
- 不做指标写入或运维操作（重启、扩缩容、清缓存）。
- 不在仓库内新增 Prometheus/Grafana 部署编排；仅消费外部实例。
- 不做按用户/租户维度的业务分析（那属于用量看板）。

## 2. 结论摘要（推荐方案）

**后端代理 + 原生 Vue 页面**：

```
Browser ──同源──> payroll-backend /api/ops/metrics/*  ──HTTP──> 外部 Prometheus /api/v1/*
                        │
                        └─ 服务端面板目录（固定 PromQL 模板） + 权限 + 超时 + 降级
```

- 前端不直连 Prometheus：避免 CORS、实例地址暴露、认证头下发。
- 不嵌入 Grafana iframe：无法与现有权限体系、双工作台菜单、空态文案统一，且增加一个外部依赖面；Grafana 继续作为深度排查入口保留外链。
- 指标名、PromQL、时间范围、步骤全部由服务端白名单控制，前端只传 `panel/group/range/instance` 枚举值。

## 3. 现状证据

| 事实 | 证据 |
| --- | --- |
| 指标已通过 Actuator 暴露 Prometheus 格式 | `payroll-common/src/main/resources/application-common.yml:492-501` |
| 公共指标 tag 固定为 `application=payroll-agent` | `application-common.yml:513-515` |
| Micrometer Prometheus 注册表已引入 | `payroll-common/pom.xml:123-124` |
| 轮次/续流/租约/SSE/模型/队列指标已埋点 | `payroll-common/.../service/TurnMetrics.java:24-45` 及全文 |
| ES 客户端耗时按 `op` 埋点 | `payroll-common/.../service/EsMetrics.java:16,26-41` |
| 执行器排队与在途按 `pool` 埋点 | `payroll-common/.../service/ExecutorMetrics.java:14-32` |
| DB 连接/Mapper/语句耗时 | `payroll-common/.../db/DbMetrics.java:29-31` |
| 解析队列/耗时/失败 | `payroll-common/.../kb/parse/ParseMetrics.java:21-23` |
| 语义路由、技能、身份、画像、保留任务指标 | `SemanticRouteMetrics.java:22-27`、`SkillMetrics.java:24-37`、`IdentityMetrics.java:8-12`、`RetentionService.java:320-323,860` |
| readyz 与 Redis 持久化 | `PayrollReadinessHealthIndicator.java:122-133`、`RedisHealthProbe.java:71-73` |
| 权限码与标签集中定义 | `payroll-common/.../support/Permissions.java:32,94-129` |
| 只读看板控制器范式 | `payroll-backend/.../web/LlmUsageController.java:19-22` |
| 写请求才进审计，GET 不审计 | `payroll-backend/.../web/AuditFilter.java:45-53` |
| 前端无图表库，现有图表为手写 SVG | `frontend/package.json` 依赖；`frontend/src/components/UsageTrendChart.vue` |
| 页面范式：60s 刷新、range 切换、requestSeq 防乱序 | `frontend/src/views/admin/UsageView.vue:9-28,118,180` |
| 菜单按权限/特性开关过滤 | `frontend/src/router/workspaces.js:55-66`、`frontend/src/components/AppLayout.vue:33-38` |
| 开发代理仅转发 `/api` | `frontend/vite.config.js:9-18` |

## 4. 选型决策

| 编号 | 问题 | 选项 | 推荐 | 理由 |
| --- | --- | --- | --- | --- |
| D1 | 数据通路 | A 后端代理；B Grafana iframe；C 前端直连 | **A** | 同源、可鉴权、可白名单、可降级；B 破坏菜单/权限/空态一致性；C 暴露地址且 CORS 不可控 |
| D2 | 页面归属 | A 治理工作台 `/platform/ops`；B 扩展 `/platform/usage` | **A** | 用量看板是业务成本视角，运行监控是 SRE 视角；权限码与刷新节奏也不同 |
| D3 | PromQL 控制 | A 服务端面板目录；B 前端传原始 PromQL | **A** | 防注入、防基数爆炸、防误查；B 等于把 Prometheus 查询能力开放给任意管理员 |
| D4 | 图表实现 | A 手写 SVG（复用现有模式）；B 引入 ECharts | **A** | 现有两张图已是 SVG；本期图形类型单一（折线/面积/柱），不引入 1MB 级依赖 |
| D5 | 时间范围与刷新 | 15m/1h/6h/24h/7d；刷新 30s/1m/5m/关，默认 1m | **按左** | 与 usage 页 60s 对齐；15m 用于故障定位，7d 用于趋势 |
| D6 | 多实例 | A 默认聚合 + 可切单实例；B 只做聚合；C 只做单实例 | **A** | 聚合看整体，实例表定位是哪台坏了 |
| D7 | Prometheus 不可用 | A 页面横幅 + 保留上次数据 + 重试；B 整页报错 | **A** | 值班场景下「旧数据 + 时间戳」比空白有用；但不能伪装成实时 |
| D8 | 实例区分 | A 使用 Prometheus 既有 `job`/`instance`；B 指标增加公共 tag `node_role` | **A（先行）** | 零改动；若外部 job 未区分 web/runtime，再按 B 增 tag（需重启，旧序列会断代） |
| D9 | 读取审计 | A 不审计；B 首次进入审计一次 | **A** | `AuditFilter` 只审写请求（`AuditFilter.java:45-53`），usage 只读接口也无审计；每 30s 轮询写审计会淹没日志。B 仅在未来合规要求时启用 |
| D10 | 缺失指标 | A 本期只展示已存在指标，缺口显式标「未采集」；B 本期补首 token、ingest 队列等埋点 | **A** | 埋点属于 PERF-00/ES 批次，避免监控页与性能整改耦合；缺口清单见 §7 |

## 5. 系统设计

### 5.1 数据流

1. 浏览器进入 `/platform/ops`，`loadMe` 已带 `ops_enabled`（见 §5.6）。
2. 前端请求 `GET /api/ops/metrics/catalog` 获取面板目录、可用实例、范围与刷新选项。
3. 切换分组/范围/实例时请求 `GET /api/ops/metrics/panels?group=...&range=...&instance=...`。
4. 后端按目录拼 PromQL，调用 Prometheus `query`/`query_range`/`label/instance/values`，统一整形后返回。
5. 前端渲染卡片、时序图与实例表；后台 tab 隐藏时暂停轮询。

### 5.2 后端接口契约

统一响应包 `ApiResponse{status,data,message}`（`ApiResponse.java`）。

| 方法 | 路径 | 参数 | 返回 |
| --- | --- | --- | --- |
| GET | `/api/ops/metrics/catalog` | 无 | `{enabled, source:"prometheus", ranges[], refreshSeconds[], groups[], panels[], instances[], modes[]}` |
| GET | `/api/ops/metrics/panels` | `group`（必填枚举）、`range`（枚举）、`instance`（可选，正则校验）、`mode`（可选 `single/cluster`） | `{generatedAt, range, step, panels:[{id,title,kind,unit,legend,series[],value?,status}]}` |
| GET | `/api/ops/metrics/instances` | 无 | `[{instance, job, lastScrapeSecondsAgo?}]`（由 `up` 与 `label/instance/values` 组合） |

约束：

- `group` ∈ `overview|chat|sse|model|queue|storage|governance`；`range` ∈ `15m|1h|6h|24h|7d`；`refreshSeconds` 由前端常量控制，不传给后端。
- `instance` 必须匹配 `^[A-Za-z0-9._:\-]{1,128}$`，且必须在 `instances` 列表内；否则 400。
- 未知 `panel/group` 返回 404；非法参数返回 400。
- Prometheus 连接失败/超时返回 503，`message="监控数据源暂不可用"`；上游返回非 2xx 或坏 JSON 返回 502 并记 WARN（不含查询全量，避免日志膨胀）。
- 单次响应上限 1 MiB；序列点上限 3000；超出截断并在 `status` 标 `TRUNCATED`。

### 5.3 后端组件

| 组件 | 位置 | 职责 |
| --- | --- | --- |
| `OpsMetricsProperties`（轻量，构造器 `@Value`） | `payroll-backend/.../ops` | 读取 `payroll.ops.metrics.*`，校验 URL 协议与超时范围，启动时非法即失败 |
| `OpsPrometheusClient` | 同上 | `java.net.http.HttpClient`（沿用 `KbElasticsearchService.java:75` 的连接超时模式）；URL 编码、超时、1 MiB 读取上限、JSON 解析 |
| `OpsPanelCatalog` | 同上 | 静态面板目录：id、分组、标题、类型、单位、PromQL 模板、图例；启动时自检 id 唯一、PromQL 非空 |
| `OpsMetricsService` | 同上 | 参数校验、模板填充、聚合、5s TTL 缓存（容量 128，键=group/range/instance/mode）、降级映射 |
| `OpsMetricsController` | `payroll-backend/.../web` | `@RequirePermission(Permissions.OPS_READ)`，只做入参与异常转换 |

实现要点：

- 复用 `java.net.http`，不新增 HTTP 客户端依赖；`ObjectMapper` 用 Spring 已装配实例。
- PromQL 填充仅允许枚举与已校验的 `instance`；字符串字面量用 JSON 转义后再拼接，杜绝引号注入。
- 缓存只缓存成功结果；失败不缓存，避免故障期把 503 固化 5s 以上。
- 日志只记录 `group/range/instance/upstreamStatus/耗时`，不记录完整 PromQL 返回值。

### 5.4 面板目录与 PromQL

命名约定：Micrometer 的点号转下划线；Counter 加 `_total`；Timer 加 `_seconds` 并带 `_count/_sum/_bucket`；公共标签 `deployment.mode` 变为 `deployment_mode`。

> 实施第一步必须用 `curl /actuator/prometheus` 实测名称后缀（尤其 `payroll.chat.turn.event.bytes` 这类以 bytes 结尾的 Summary），以实测为准回填目录；目录单测同时锁定「引用的指标名存在于常量清单」。

#### 5.4.1 总览（overview，卡片）

| id | 面板 | PromQL | 说明 |
| --- | --- | --- | --- |
| `ov.readyz` | 就绪状态 | `min(payroll_readyz_status{deployment_mode=~"$mode"})` | 1 正常 / 0 降级；实例表看具体失败项 |
| `ov.turns.active` | 进行中轮次 | `sum(payroll_chat_turns_active)` | 瞬时值 |
| `ov.sse.connections` | SSE 在线连接 | `sum(payroll_sse_connections)` | 与前端断线重连对照 |
| `ov.turn.p95` | 轮次耗时 P95 | `histogram_quantile(0.95, sum by (le) (rate(payroll_turn_duration_seconds_bucket{outcome="success"}[5m])))` | 单位秒 |
| `ov.model.err` | 模型错误率 | `100 * sum(rate(payroll_model_duration_seconds_count{outcome="error"}[5m])) / clamp_min(sum(rate(payroll_model_duration_seconds_count[5m])), 0.001)` | 百分比 |
| `ov.reject.rate` | 拒绝速率 | `sum(rate(payroll_chat_stream_rejected_total[5m])) + sum(rate(payroll_chat_quota_rejected_total[5m]))` | 次/秒，按 reason 下钻 |

#### 5.4.2 对话链路（chat）

| id | 面板 | PromQL 模板 |
| --- | --- | --- |
| `chat.turn.p95` | 轮次 P95（按 path） | `histogram_quantile(0.95, sum by (le, path) (rate(payroll_turn_duration_seconds_bucket{deployment_mode=~"$mode"}[5m])))` |
| `chat.turn.outcomes` | 轮次结果速率 | `sum by (outcome) (rate(payroll_turn_duration_seconds_count{deployment_mode=~"$mode"}[5m]))` |
| `chat.rejected` | 队列拒绝（按 reason） | `sum by (reason) (rate(payroll_chat_stream_rejected_total[5m]))` |
| `chat.quota` | 配额拒绝 | `sum(rate(payroll_chat_quota_rejected_total[5m]))` |
| `chat.expired` | 轮次失效（按 reason） | `sum by (reason) (rate(payroll_chat_turn_expired_total[5m]))` |
| `chat.resume.p95` | 续流追平 P95 | `histogram_quantile(0.95, sum by (le) (rate(payroll_chat_turn_resume_seconds_bucket[5m])))` |
| `chat.replay.avg` | 单次重放事件数 | `sum(rate(payroll_chat_turn_replay_events_sum[5m])) / clamp_min(sum(rate(payroll_chat_turn_replay_events_count[5m])), 0.001)` |
| `chat.gap` | 续流缺口速率 | `sum(rate(payroll_chat_turn_gap_total[5m]))` |
| `chat.lease` | 租约异常 | `sum(rate(payroll_chat_turn_lease_lost_total[5m]))`、`sum(rate(payroll_chat_lease_renew_failed_total[5m]))` |
| `chat.heartbeat.p95` | 心跳写库 P95 | `histogram_quantile(0.95, sum by (le) (rate(payroll_chat_heartbeat_write_seconds_bucket[5m])))` |
| `chat.degrade` | 事件总线降级/不可用 | `sum(rate(payroll_chat_turn_degrade_total[5m]))`、`sum(rate(payroll_chat_event_bus_unavailable_total[5m]))` |
| `chat.budget` | runtime 提交预算耗尽 | `sum(rate(payroll_runtime_submit_budget_exhausted_total[5m]))` |
| `chat.event.bytes` | 单事件负载 P95 | `histogram_quantile(0.95, sum by (le) (rate(payroll_chat_turn_event_bytes_bucket[5m])))`（名称待实测） |

#### 5.4.3 SSE 推送（sse）

| id | 面板 | PromQL |
| --- | --- | --- |
| `sse.conn` | 在线连接 | `sum by (instance) (payroll_sse_connections)` |
| `sse.hubs` | Hub/订阅/慢客户端 | `sum(payroll_sse_hubs)`、`sum(payroll_sse_subscribers)`、`sum(payroll_sse_slow_clients)` |
| `sse.write.queue` | 写池排队/在途/停滞 | `sum(payroll_sse_write_queue)`、`sum(payroll_sse_write_inflight)`、`sum(payroll_sse_write_stalled)` |
| `sse.write.rejected` | 写拒绝/写超时 | `sum(rate(payroll_sse_write_rejected_total[5m]))`、`sum(rate(payroll_sse_write_timeout_total[5m]))` |
| `sse.gap` | 订阅缺口 | `sum(rate(payroll_sse_subscription_gap_total[5m]))` |
| `sse.poll.p95` | Hub 轮询排队 P95 | `histogram_quantile(0.95, sum by (le) (rate(payroll_sse_hub_poll_queue_seconds_bucket[5m])))` |

#### 5.4.4 模型（model）

| id | 面板 | PromQL |
| --- | --- | --- |
| `model.p95` | 模型耗时 P95（plane/model） | `histogram_quantile(0.95, sum by (le, plane, model) (rate(payroll_model_duration_seconds_bucket[5m])))` |
| `model.err` | 错误率（plane/model） | `100 * sum by (plane, model) (rate(payroll_model_duration_seconds_count{outcome="error"}[5m])) / clamp_min(sum by (plane, model) (rate(payroll_model_duration_seconds_count[5m])), 0.001)` |
| `model.failover` | 连接级切换 | `sum by (plane) (rate(payroll_model_failover_total[5m]))` |

#### 5.4.5 队列与配额（queue）

| id | 面板 | PromQL |
| --- | --- | --- |
| `queue.depth` | 执行器排队（pool） | `sum by (pool) (payroll_executor_queue)` |
| `queue.active` | 执行器在途（pool） | `sum by (pool) (payroll_executor_active)` |
| `queue.reject` | 拒绝原因分布 | `sum by (reason) (rate(payroll_chat_stream_rejected_total[5m]))` |
| `queue.runtime` | runtime 预算 | `sum(rate(payroll_runtime_submit_budget_exhausted_total[5m]))` |

#### 5.4.6 存储与任务（storage）

| id | 面板 | PromQL |
| --- | --- | --- |
| `store.es.p95` | ES 客户端 P95（op） | `histogram_quantile(0.95, sum by (le, op) (rate(payroll_es_duration_seconds_bucket[5m])))` |
| `store.db.calls` | Mapper 调用速率 | `sum by (statement) (rate(payroll_db_mapper_calls_total[5m]))` |
| `store.db.p95` | 语句 P95（分位数发布） | `payroll_db_statement_duration_seconds{quantile="0.95", statement=~"$statement"}` |
| `store.db.conn` | 连接获取速率 | `sum(rate(hikaricp_connections_acquire_seconds_count[5m]))` |
| `store.parse` | 解析队列/失败 | `payroll_kb_parse_queue`、`sum by (outcome, engine) (rate(payroll_kb_parse_failures_total[5m]))` |
| `store.ocr` | OCR 失败（engine） | `sum by (engine) (rate(payroll_kb_ocr_failures_total[5m]))` |
| `store.retention` | 保留任务删除/跳过/耗时 | `sum by (table) (rate(payroll_retention_rows_total{state="deleted"}[5m]))`、`sum(rate(payroll_retention_skipped_total[5m]))`、`histogram_quantile(0.95, sum by (le) (rate(payroll_retention_duration_seconds_bucket[5m])))` |

> `store.db.p95` 使用 `publishPercentiles`（`DbMetrics.java:84-88`），Prometheus 暴露的是 `quantile` 标签序列而非 bucket；面板实现按摘要型处理，不要套 `histogram_quantile`。`statement` 基数高，只展示 Top 10。

#### 5.4.7 治理与启动（governance）

| id | 面板 | PromQL |
| --- | --- | --- |
| `gov.readyz` | readyz 失败项 | `payroll_readyz_failing`、`payroll_readyz_status` |
| `gov.redis` | Redis 持久化 | `payroll_redis_persistence_ok` |
| `gov.warmup` | 预热结果 | `sum by (result) (rate(payroll_agent_warmup_total[5m]))`、`histogram_quantile(0.95, sum by (le) (rate(payroll_agent_warmup_duration_seconds_bucket[5m])))` |
| `gov.citation` | 引用校验失败 | `sum by (path) (rate(payroll_kb_citation_invalid_total[5m]))` |
| `gov.drift` | 定义漂移 | `sum by (mode) (rate(payroll_agent_definition_drift_total[5m]))` |
| `gov.config` | 配置失效 | `sum by (target, action) (rate(payroll_config_invalidation_total[5m]))` |
| `gov.usage.dropped` | 用量丢弃 | `sum(payroll_usage_dropped)` |
| `gov.router` | 语义路由 | `sum by (reason) (rate(payroll_router_semantic_reason_total[5m]))`、`histogram_quantile(0.95, sum by (le) (rate(payroll_router_semantic_latency_seconds_bucket[5m])))` |
| `gov.skill` | 技能目录构建/缓存 | `histogram_quantile(0.95, sum by (le) (rate(skill_catalog_build_duration_seconds_bucket[5m])))`、`skill_content_cache_hit_ratio` |

### 5.5 前端信息架构

- 路由：`/platform/ops`，`name=ops`，`workspace=governance`，菜单 `{label:'运行监控', icon:'ops', order:45, permission:'ops:read', feature:'ops'}`。
- 页签（Element Plus `el-tabs`）：总览 / 对话 / SSE / 模型 / 队列 / 存储 / 治理 / 实例。
- 顶部工具条：时间范围（15m/1h/6h/24h/7d）、自动刷新（30s/1m/5m/关，默认 1m）、实例下拉（全部 + 列表）、手动刷新、数据时间戳。
- 总览：6 张 KPI 卡 + 两张主图（轮次 P95、拒绝/错误速率）+ 实例健康表。
- 其余页签：2–3 列卡片网格，每张图 240–280px 高，复用 `UsageTrendChart` 的坐标计算方式抽成 `OpsTimeSeriesChart.vue`。
- 实例表列：实例、job、就绪、进行中轮次、SSE 连接、写池排队、模型错误率、最近采集时间。
- 空态与降级：
  - 无数据：图内显示「当前时间窗无数据」，不显示空白坐标轴。
  - Prometheus 不可用：页头横幅「监控数据源暂不可用，展示上次成功数据（HH:mm:ss）」，按钮「重试」；自动刷新继续但指数退避上限 5 分钟。
  - 未配置/未启用：整页说明「未配置 Prometheus 地址」，并隐藏菜单（见 §5.6）。
- 交互约束：切换筛选使用 `requestSeq` 丢弃过期响应（沿用 `UsageView.vue:118` 的模式）；页面隐藏时停轮询（`document.visibilityState`）；离开页面清理定时器与 AbortController。

### 5.6 配置与开关

新增配置（`payroll-backend` 侧，环境变量优先）：

| 配置 | 环境变量 | 默认 | 说明 |
| --- | --- | --- | --- |
| `payroll.ops.metrics.enabled` | `PAYROLL_OPS_METRICS_ENABLED` | `false` | 总开关；关闭时接口 503、菜单隐藏 |
| `payroll.ops.metrics.prometheus-url` | `PAYROLL_PROMETHEUS_URL` | 空 | 例：`http://prometheus.internal:9090`；启用时必填，非法 URL 启动失败 |
| `payroll.ops.metrics.connect-timeout-ms` | 同名大写 | `1000` | 连接超时 |
| `payroll.ops.metrics.request-timeout-ms` | 同名大写 | `2500` | 单次查询超时；需小于前端轮询间隔 |
| `payroll.ops.metrics.max-points` | 同名大写 | `3000` | 单序列点数上限 |
| `payroll.ops.metrics.bearer-token` | `PAYROLL_PROMETHEUS_TOKEN` | 空 | 可选；仅进请求头，不落日志、不回显 |

菜单显隐：

- `AuthController` 的 `AuthState` 增加 `ops_enabled`（装配 `payroll.ops.metrics.enabled`），前端 `auth.opsEnabled` 与 `AppLayout` 的 features 增加 `ops`，与 `profile/prompt` 同模式（`AuthController.java:32-33`、`AppLayout.vue:33-38`）。
- 权限 `ops:read` 仍独立存在：关闭开关时即使有权限也不显示；启用后仅授权者可见。

### 5.7 安全与权限

1. 新增 `Permissions.OPS_READ = "ops:read"`，标签「查看运行监控」；只加入 `ALL`（ADMIN），不加入 HR/VIEWER（`Permissions.java:52-85`）。
2. 前端 `PERMISSION_GROUPS.governance.codes` 增加 `ops:read`（`frontend/src/router/workspaces.js:72`）。
3. 控制器 `@RequirePermission(Permissions.OPS_READ)`；401/403 由既有拦截器处理。
4. GET 只读接口不写审计（D9；`AuditFilter.java:45-53` 只拦写请求），与 `LlmUsageController` 一致。
5. Prometheus 地址仅来自配置；不接受请求传入 URL 或 PromQL；不暴露 `/api/v1/*` 透传。
6. `bearer-token` 只从环境变量读，绝不写日志、错误信息或响应。
7. 响应与日志脱敏：不返回 Prometheus 原始错误体；上游错误只记状态码与耗时。

## 6. 前端文件与改造点

| 文件 | 改动 |
| --- | --- |
| `frontend/src/views/admin/OpsView.vue` | 新增页面：页签、工具条、加载/空态/降级 |
| `frontend/src/components/OpsTimeSeriesChart.vue` | 新增折线/面积图，坐标与抽稀逻辑参考 `UsageTrendChart.vue` |
| `frontend/src/components/OpsMetricCard.vue` | 新增 KPI 卡（值、单位、状态色） |
| `frontend/src/components/OpsInstanceTable.vue` | 新增实例表 |
| `frontend/src/router/index.js` | 注册路由与菜单；`ICONS` 增加 `ops` |
| `frontend/src/router/workspaces.js` | 治理权限分组加入 `ops:read`；审计动作前缀可选加入 `ops` |
| `frontend/src/stores/auth.js` | 增加 `opsEnabled` 状态 |
| `frontend/src/components/AppLayout.vue` | features 增加 `ops` |
| `frontend/tests/unit/ops-view.test.js` | 新增单测 |

不改动对话、用量、审计、知识库页面与现有图表组件。

## 7. 缺失与不确定指标

| 指标 | 现状 | 本期处理 |
| --- | --- | --- |
| 首 token 耗时 | 未埋点（PERF-00 待办） | 面板留空位，标「未采集」；不在本期补 |
| `payroll.kb.ingest.queue.depth` | 仅文档中出现，代码未实现（architecture-hardening-prd 标「待补」） | 不展示；解析排队用 `payroll_kb_parse_queue` |
| HTTP 429 总量 | 无独立 meter；拒绝由 `stream.rejected`/`quota.rejected` 表达 | 总览合并为「拒绝速率」；不解析 access log |
| `payroll.chat.dual.lag` | ES 规格 v0.3 规划中，未实现 | ES 落地后再加面板 |
| 每实例角色（web/runtime） | 公共 tag 只有 `application=payroll-agent` | 先用 Prometheus `job` 区分；若 job 未区分，按 D8-B 增加 `node_role` tag（另立小批） |

## 8. 测试与验收

### 8.1 后端

- `OpsPanelCatalogTest`：id 唯一；每个模板引用的指标名属于白名单常量；分组非空；不含请求可控字符串。
- `OpsPrometheusClientTest`：URL 编码、超时、1 MiB 截断、坏 JSON → 受检异常。
- `OpsMetricsServiceTest`：范围/实例校验；模板填充转义；5s 缓存只缓存成功。
- `OpsMetricsWebTest`（`payroll-tests`，`@Tag("integration")`）：
  - 未登录 401；VIEWER 403；ADMIN 200。
  - 用本地 `com.sun.net.httpserver.HttpServer` 伪造 Prometheus：`query_range` 返回固定矩阵；断言响应整形。
  - 非法 `range` 400；未知 `panel/group` 404；`instance` 含引号 400。
  - 上游超时/连接拒绝 → 503；上游 500/坏 JSON → 502。
  - `enabled=false` → 503。

### 8.2 前端

- `tests/unit/ops-view.test.js`：
  - 正常数据渲染 KPI 与图表容器。
  - 空序列显示「当前时间窗无数据」。
  - 503 显示降级横幅并保留旧数据。
  - 403 显示「没有查看监控数据的权限（ops:read）」。
  - 切换范围后请求参数正确；过期响应被丢弃。
- `npm run test`、`npm run build` 通过。

### 8.3 DoD

1. `mvn -o -q -DskipTests package` 通过。
2. `mvn -o -q -pl payroll-tests -Dtest=OpsMetricsWebTest,OpsPanelCatalogTest,OpsPrometheusClientTest test` 通过。
3. `npm run test`、`npm run build` 通过。
4. 菜单在 ADMIN 可见、VIEWER 不可见；关闭开关后 ADMIN 也不可见且接口 503。
5. 本机接真实 Prometheus 打开总览与至少 3 个分组，图与 `/actuator/prometheus` 原始值抽样一致（记录截图与时间）。
6. 拔掉 Prometheus（或改错地址）后页面 3s 内出现降级横幅，其他管理页不受影响。
7. 文档回写：README/部署文档补充 `PAYROLL_PROMETHEUS_URL` 与外部 scrape job 建议。

## 9. 实施批次

| 批次 | 内容 | 依赖 |
| --- | --- | --- |
| R1 | 权限码、配置与校验、`OpsPrometheusClient`、面板目录、`OpsMetricsService/Controller`、后端测试 | D1–D4、D10 |
| R2 | 路由/菜单/权限分组、`opsEnabled`、页面与三个组件、前端单测 | R1 |
| R3 | 真实 Prometheus 联调、名称后缀校正、空态/降级、截图验收、文档 | R2 |
| R4（可选） | 若 job 未区分角色：增加 `node_role` 公共 tag；后续接 `payroll.chat.dual.lag`、首 token | D8、ES/PERF 批次 |

## 10. 风险

| 风险 | 影响 | 缓解 |
| --- | --- | --- |
| 指标名后缀与预期不符 | 面板空数据 | 实施第一步用 `/actuator/prometheus` 实测；目录单测锁定名称 |
| 高基数标签（statement/model/instance） | Prometheus 查询变慢、页面卡 | Top N、默认聚合、点数上限、5s 缓存 |
| Prometheus 保留期短于 7d | 长窗口空图被误判为故障 | 页面标注「保留期不足 7 天时仅显示已有区间」 |
| 外部 job 未区分 web/runtime | 实例表语义混乱 | 先按 job 展示原始标签；必要时 D8-B 加 tag |
| 轮询放大 | 多管理员多标签页重复查询 | 5s 服务端缓存 + 页面隐藏暂停 + 前端 AbortController |
| 共享 `application` tag | 误把 parser 指标算进对话 | 查询默认限定 `job`；目录按 job 选择 |

## 11. 待拍板

| 编号 | 决策 | 推荐 |
| --- | --- | --- |
| D1 | 后端代理 / Grafana iframe / 前端直连 | 后端代理 |
| D2 | 新页 `/platform/ops` / 并入用量看板 | 新页 |
| D3 | 服务端 PromQL 目录 / 前端传 PromQL | 服务端目录 |
| D4 | 手写 SVG / 引入 ECharts | 手写 SVG |
| D5 | 范围与刷新默认值 | 15m/1h/6h/24h/7d；默认 1h、1m 刷新 |
| D6 | 多实例展示 | 聚合 + 实例切换 + 实例表 |
| D7 | Prometheus 不可用 | 横幅 + 旧数据 + 重试 |
| D8 | 实例区分 | 先用 job/instance；必要时加 node_role |
| D9 | 读取审计 | 不审计；合规要求时首次进入审计一次 |
| D10 | 缺失指标 | 本期只展示已有，缺口显式标注 |

D1–D10 确认后进入 R1。

## 12. 实施状态（2026-12-12）

### 12.1 验证结果

| 检查 | 结果 |
| --- | --- |
| `mvn -o -q -DskipTests package` | 通过（exit 0） |
| `mvn -o -q -pl payroll-tests -am -Dtest=OpsMetricsWebTest,OpsMetricsDisabledWebTest,OpsPanelCatalogTest,OpsPrometheusClientTest,OpsMetricsServiceTest test` | 通过（exit 0） |
| `npm run test` | 通过：9 个文件 / 67 个用例 |
| `npm run build` | 通过（`OpsView` chunk 约 17 kB） |
| DoD 5（真实 Prometheus 抽样、截图） | **未完成**：本机 `127.0.0.1:9090/-/ready` 探活返回 `NO_LOCAL_PROM`，无可用 Prometheus |
| DoD 6（拔线 3s 内降级横幅） | **未完成**：同上，需在部署了 Prometheus 的目标环境补做 |

DoD 1–4、7 已完成；5–6 的补验步骤：按 README「运行监控页」启动后，选总览 + 至少 3 个分组，
把图上末值与 `/actuator/prometheus` 原始序列抽样对照并截图；再把 `PAYROLL_PROMETHEUS_URL`
改成不可达地址重启或断网，确认 3 秒内出现「监控数据源暂不可用」横幅且其他管理页正常。

### 12.2 与本文的偏差

1. **实例表列**：§5.5 计划「实例、job、就绪、进行中轮次、SSE 连接、写池排队、模型错误率、最近采集时间」；
   实现只展示接口已有的 实例 / job / 最近采集 / 采集状态。就绪、轮次、SSE 连接等属于各分组面板，
   选中实例后在其他页签查看，避免实例表逐行发一次 PromQL。
2. **步长与刷新**：服务端 `stepSeconds` 固定为 15m→30s、1h→60s、6h→300s、24h→600s、7d→1800s；
   目录里的 `refresh_seconds` 仅作展示建议，实际轮询由前端常量 `[30,60,300,0]` 控制，默认 60s，
   失败指数退避、上限 300s，页签隐藏时暂停。
3. **`chat.first.token`**：标记 `available=false`、无查询，页面显示「指标未采集」，待 PERF-00 埋点后再开放。
4. **预热/保留耗时**：这两类 Timer 未暴露 `_bucket`，`gov.warmup` 与 `store.retention` 用
   `rate(_sum) / rate(_count)` 求平均耗时，未用 `histogram_quantile`；`store.db.p95` 仍按摘要型 `quantile` 标签读取。
5. **读取审计**：按 D9-A，`GET /api/ops/metrics/*` 不写审计（与 `AuditFilter` 只审写请求一致）。
6. **实例发现**：目录与面板请求都会触发实例列表刷新；实例过滤走 `instance` 标签精确匹配，聚合默认不限定实例。
7. **503 错误卡标题**：面板 503 且无缓存时整卡显示「监控数据源不可用」+「监控数据源暂不可用，请稍后重试。」+「重新加载」；有缓存时仍按 §5.5 显示降级横幅并保留旧数据。catalog 503 只会发生在总开关关闭（`OpsMetricsService.catalog()` 先 `requireEnabled()`，实例读取失败则降级为 200 空列表），此时整页显示「运行监控未启用」，与 §5.5「未配置/未启用」一致。
