package io.agentscope.examples.payroll.ops;

import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 运行监控面板目录：PromQL 全部是服务端常量，前端只传分组与实例等枚举。
 *
 * <p>模板中的 {@code $modeFilter} 与 {@code $instanceFilter} 由服务层替换成合法的标签选择器，
 * 其余字符不可由请求控制。
 */
@Component
public class OpsPanelCatalog {

    public static final List<String> RANGES = List.of("15m", "1h", "6h", "24h", "7d");
    public static final List<String> MODES = List.of("single", "cluster");
    public static final String DEFAULT_RANGE = "1h";

    /** 指标名白名单，供目录单测锁定（只列 Prometheus 暴露名）。 */
    private static final Set<String> KNOWN_METRICS =
            Set.of(
                    "payroll_readyz_status",
                    "payroll_readyz_failing",
                    "payroll_chat_turns_active",
                    "payroll_sse_connections",
                    "payroll_turn_duration_seconds_bucket",
                    "payroll_turn_duration_seconds_count",
                    "payroll_model_duration_seconds_bucket",
                    "payroll_model_duration_seconds_count",
                    "payroll_chat_stream_rejected_total",
                    "payroll_chat_quota_rejected_total",
                    "payroll_chat_turn_expired_total",
                    "payroll_chat_turn_resume_seconds_bucket",
                    "payroll_chat_turn_replay_events_sum",
                    "payroll_chat_turn_replay_events_count",
                    "payroll_chat_turn_gap_total",
                    "payroll_chat_turn_lease_lost_total",
                    "payroll_chat_lease_renew_failed_total",
                    "payroll_chat_heartbeat_write_seconds_bucket",
                    "payroll_chat_turn_degrade_total",
                    "payroll_chat_event_bus_unavailable_total",
                    "payroll_runtime_submit_budget_exhausted_total",
                    "payroll_chat_turn_event_bytes_bucket",
                    "payroll_sse_hubs",
                    "payroll_sse_subscribers",
                    "payroll_sse_slow_clients",
                    "payroll_sse_write_queue",
                    "payroll_sse_write_inflight",
                    "payroll_sse_write_stalled",
                    "payroll_sse_write_rejected_total",
                    "payroll_sse_write_timeout_total",
                    "payroll_sse_subscription_gap_total",
                    "payroll_sse_hub_poll_queue_seconds_bucket",
                    "payroll_model_failover_total",
                    "payroll_executor_queue",
                    "payroll_executor_active",
                    "payroll_es_duration_seconds_bucket",
                    "payroll_db_mapper_calls_total",
                    "payroll_db_statement_duration_seconds",
                    "hikaricp_connections_acquire_seconds_count",
                    "payroll_kb_parse_queue",
                    "payroll_kb_parse_failures_total",
                    "payroll_kb_ocr_failures_total",
                    "payroll_retention_rows_total",
                    "payroll_retention_skipped_total",
                    "payroll_retention_duration_seconds_sum",
                    "payroll_retention_duration_seconds_count",
                    "payroll_redis_persistence_ok",
                    "payroll_agent_warmup_total",
                    "payroll_agent_warmup_duration_seconds_sum",
                    "payroll_agent_warmup_duration_seconds_count",
                    "payroll_kb_citation_invalid_total",
                    "payroll_agent_definition_drift_total",
                    "payroll_config_invalidation_total",
                    "payroll_usage_dropped",
                    "payroll_router_semantic_reason_total",
                    "payroll_router_semantic_latency_seconds_bucket",
                    "skill_catalog_build_duration_seconds_bucket",
                    "skill_content_cache_hit_ratio");

    private static final List<Group> GROUPS =
            List.of(
                    new Group("overview", "总览", "就绪、轮次、连接、错误与拒绝的核心读数"),
                    new Group("chat", "对话链路", "轮次耗时、续流、租约、心跳与拒绝"),
                    new Group("sse", "SSE 推送", "连接、Hub、写池与订阅缺口"),
                    new Group("model", "模型调用", "分平面/模型耗时、错误率与切换"),
                    new Group("queue", "队列与配额", "执行器排队与 runtime 预算"),
                    new Group("storage", "存储与任务", "ES、DB、解析、OCR 与保留任务"),
                    new Group("governance", "治理与启动", "readyz、预热、路由、技能与配置失效"));

    private static final List<Panel> PANELS = build();

    public List<Group> groups() {
        return GROUPS;
    }

    public List<Panel> panels() {
        return PANELS;
    }

    public List<Panel> panels(String group) {
        return PANELS.stream().filter(panel -> panel.group().equals(group)).toList();
    }

    public Panel panel(String id) {
        return PANELS.stream().filter(panel -> panel.id().equals(id)).findFirst().orElse(null);
    }

    public static boolean knownGroup(String group) {
        return GROUPS.stream().anyMatch(item -> item.key().equals(group));
    }

    public static Set<String> knownMetrics() {
        return KNOWN_METRICS;
    }

    public record Group(String key, String title, String description) {
    }

    /** instant=true 时走 /query（单值/瞬时排行），否则走 /query_range。 */
    public record PanelQuery(String label, String expr, boolean instant, List<String> legendLabels) {

        public static PanelQuery range(String label, String expr, String... legendLabels) {
            return new PanelQuery(label, expr, false, List.of(legendLabels));
        }

        public static PanelQuery instant(String label, String expr, String... legendLabels) {
            return new PanelQuery(label, expr, true, List.of(legendLabels));
        }
    }

    public record Panel(
            String id,
            String group,
            String title,
            String kind,
            String unit,
            String description,
            boolean available,
            List<PanelQuery> queries) {
    }

    private static List<Panel> build() {
        return List.of(
                // ---------- 总览 ----------
                new Panel(
                        "ov.readyz",
                        "overview",
                        "就绪状态",
                        "stat",
                        "bool",
                        "1 正常 / 0 降级；具体失败项见治理页签",
                        true,
                        List.of(PanelQuery.instant("就绪", "min(payroll_readyz_status{$modeFilter$instanceFilter})"))),
                new Panel(
                        "ov.turns.active",
                        "overview",
                        "进行中轮次",
                        "stat",
                        "count",
                        "当前进行中的对话轮次",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "进行中", "sum(payroll_chat_turns_active{$modeFilter$instanceFilter})"))),
                new Panel(
                        "ov.sse.connections",
                        "overview",
                        "SSE 在线连接",
                        "stat",
                        "count",
                        "当前 SSE 长连接数",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "在线连接", "sum(payroll_sse_connections{$instanceFilter})"))),
                new Panel(
                        "ov.turn.p95",
                        "overview",
                        "轮次耗时 P95",
                        "stat",
                        "seconds",
                        "成功轮次的执行段耗时 P95",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(payroll_turn_duration_seconds_bucket{outcome=\"success\"$modeFilter$instanceFilter}[5m])))"))),
                new Panel(
                        "ov.model.err",
                        "overview",
                        "模型错误率",
                        "stat",
                        "percent",
                        "5 分钟窗口的模型调用错误占比",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "错误率",
                                        "100 * sum(rate(payroll_model_duration_seconds_count{outcome=\"error\"$instanceFilter}[5m])) "
                                                + "/ clamp_min(sum(rate(payroll_model_duration_seconds_count{$instanceFilter}[5m])), 0.001)"))),
                new Panel(
                        "ov.reject.rate",
                        "overview",
                        "拒绝速率",
                        "stat",
                        "rate",
                        "队列拒绝 + 配额拒绝，次/秒",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "拒绝",
                                        "sum(rate(payroll_chat_stream_rejected_total{$instanceFilter}[5m])) "
                                                + "+ sum(rate(payroll_chat_quota_rejected_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "ov.turn.p95.series",
                        "overview",
                        "轮次耗时 P95 趋势",
                        "series",
                        "seconds",
                        "成功轮次的执行段耗时 P95",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(payroll_turn_duration_seconds_bucket{outcome=\"success\"$modeFilter$instanceFilter}[5m])))"))),
                new Panel(
                        "ov.model.err.series",
                        "overview",
                        "模型错误率趋势",
                        "series",
                        "percent",
                        "模型调用错误占比",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "错误率",
                                        "100 * sum(rate(payroll_model_duration_seconds_count{outcome=\"error\"$instanceFilter}[5m])) "
                                                + "/ clamp_min(sum(rate(payroll_model_duration_seconds_count{$instanceFilter}[5m])), 0.001)"))),

                // ---------- 对话链路 ----------
                new Panel(
                        "chat.turn.p95",
                        "chat",
                        "轮次耗时 P95（按链路）",
                        "series",
                        "seconds",
                        "path 区分 STATIC / FLOW / TEAM 等链路",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le, path) "
                                                + "(rate(payroll_turn_duration_seconds_bucket{$modeFilter$instanceFilter}[5m])))",
                                        "path"))),
                new Panel(
                        "chat.turn.outcomes",
                        "chat",
                        "轮次结果速率",
                        "series",
                        "rate",
                        "按 success / failed / released 分组",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "结果",
                                        "sum by (outcome) "
                                                + "(rate(payroll_turn_duration_seconds_count{$modeFilter$instanceFilter}[5m]))",
                                        "outcome"))),
                new Panel(
                        "chat.rejected",
                        "chat",
                        "队列拒绝（按原因）",
                        "series",
                        "rate",
                        "reason 区分 executor / tail / runtime",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "拒绝",
                                        "sum by (reason) (rate(payroll_chat_stream_rejected_total{$instanceFilter}[5m]))",
                                        "reason"))),
                new Panel(
                        "chat.quota",
                        "chat",
                        "配额拒绝",
                        "series",
                        "rate",
                        "并发配额已满被拒绝的请求",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "配额拒绝",
                                        "sum(rate(payroll_chat_quota_rejected_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "chat.expired",
                        "chat",
                        "轮次失效（按原因）",
                        "series",
                        "rate",
                        "reason 区分 no-events / deadline / lease",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "失效",
                                        "sum by (reason) (rate(payroll_chat_turn_expired_total{$modeFilter$instanceFilter}[5m]))",
                                        "reason"))),
                new Panel(
                        "chat.resume.p95",
                        "chat",
                        "续流追平 P95",
                        "series",
                        "seconds",
                        "从建立连接到重放耗尽",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(payroll_chat_turn_resume_seconds_bucket{$modeFilter$instanceFilter}[5m])))"))),
                new Panel(
                        "chat.replay.avg",
                        "chat",
                        "单次重放事件数",
                        "series",
                        "count",
                        "重放事件数平均值",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "平均事件数",
                                        "sum(rate(payroll_chat_turn_replay_events_sum{$modeFilter$instanceFilter}[5m])) "
                                                + "/ clamp_min(sum(rate(payroll_chat_turn_replay_events_count{$modeFilter$instanceFilter}[5m])), 0.001)"))),
                new Panel(
                        "chat.gap",
                        "chat",
                        "续流缺口速率",
                        "series",
                        "rate",
                        "客户端游标早于保留事件",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "缺口",
                                        "sum(rate(payroll_chat_turn_gap_total{$modeFilter$instanceFilter}[5m]))"))),
                new Panel(
                        "chat.lease",
                        "chat",
                        "租约异常",
                        "series",
                        "rate",
                        "租约丢失与续约失败",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "租约丢失",
                                        "sum(rate(payroll_chat_turn_lease_lost_total{$modeFilter$instanceFilter}[5m]))"),
                                PanelQuery.range(
                                        "续约失败",
                                        "sum(rate(payroll_chat_lease_renew_failed_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "chat.heartbeat.p95",
                        "chat",
                        "心跳写库 P95",
                        "series",
                        "seconds",
                        "持续升高说明写库或连接池成为瓶颈",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(payroll_chat_heartbeat_write_seconds_bucket{$modeFilter$instanceFilter}[5m])))"))),
                new Panel(
                        "chat.degrade",
                        "chat",
                        "事件总线降级/不可用",
                        "series",
                        "rate",
                        "进程内降级与集群硬失败",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "降级",
                                        "sum(rate(payroll_chat_turn_degrade_total{$modeFilter$instanceFilter}[5m]))"),
                                PanelQuery.range(
                                        "不可用",
                                        "sum(rate(payroll_chat_event_bus_unavailable_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "chat.budget",
                        "chat",
                        "runtime 提交预算耗尽",
                        "series",
                        "rate",
                        "runtime 排队超过预算被拒绝",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "预算耗尽",
                                        "sum(rate(payroll_runtime_submit_budget_exhausted_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "chat.event.bytes",
                        "chat",
                        "单事件负载 P95",
                        "series",
                        "bytes",
                        "单条轮次事件 UTF-8 字节数",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(payroll_chat_turn_event_bytes_bucket{$modeFilter$instanceFilter}[5m])))"))),
                new Panel(
                        "chat.first.token",
                        "chat",
                        "首 token 耗时",
                        "series",
                        "seconds",
                        "指标未埋点（PERF-00 待办），本期不展示",
                        false,
                        List.of()),

                // ---------- SSE ----------
                new Panel(
                        "sse.conn",
                        "sse",
                        "在线连接（按实例）",
                        "series",
                        "count",
                        "sum by instance",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "连接数",
                                        "sum by (instance) (payroll_sse_connections{$instanceFilter})",
                                        "instance"))),
                new Panel(
                        "sse.hubs",
                        "sse",
                        "Hub/订阅/慢客户端",
                        "series",
                        "count",
                        "SSE 推送内部规模",
                        true,
                        List.of(
                                PanelQuery.range("Hub", "sum(payroll_sse_hubs{$instanceFilter})"),
                                PanelQuery.range("订阅", "sum(payroll_sse_subscribers{$instanceFilter})"),
                                PanelQuery.range("慢客户端", "sum(payroll_sse_slow_clients{$instanceFilter})"))),
                new Panel(
                        "sse.write.queue",
                        "sse",
                        "写池排队/在途/停滞",
                        "series",
                        "count",
                        "写池压力与停滞订阅",
                        true,
                        List.of(
                                PanelQuery.range("排队", "sum(payroll_sse_write_queue{$instanceFilter})"),
                                PanelQuery.range("在途", "sum(payroll_sse_write_inflight{$instanceFilter})"),
                                PanelQuery.range("停滞", "sum(payroll_sse_write_stalled{$instanceFilter})"))),
                new Panel(
                        "sse.write.rejected",
                        "sse",
                        "写拒绝/写超时",
                        "series",
                        "rate",
                        "队列满拒绝与 watchdog 摘除",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "写拒绝",
                                        "sum(rate(payroll_sse_write_rejected_total{$instanceFilter}[5m]))"),
                                PanelQuery.range(
                                        "写超时",
                                        "sum(rate(payroll_sse_write_timeout_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "sse.gap",
                        "sse",
                        "订阅缺口",
                        "series",
                        "rate",
                        "缓冲裁剪、队列溢出或写池拒绝",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "缺口",
                                        "sum(rate(payroll_sse_subscription_gap_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "sse.poll.p95",
                        "sse",
                        "Hub 轮询排队 P95",
                        "series",
                        "seconds",
                        "poller 任务从提交到执行",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(payroll_sse_hub_poll_queue_seconds_bucket{$instanceFilter}[5m])))"))),

                // ---------- 模型 ----------
                new Panel(
                        "model.p95",
                        "model",
                        "模型耗时 P95（plane/model）",
                        "series",
                        "seconds",
                        "单次底层模型调用",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le, plane, model) "
                                                + "(rate(payroll_model_duration_seconds_bucket{$instanceFilter}[5m])))",
                                        "plane",
                                        "model"))),
                new Panel(
                        "model.err",
                        "model",
                        "错误率（plane/model）",
                        "series",
                        "percent",
                        "5 分钟窗口",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "错误率",
                                        "100 * sum by (plane, model) "
                                                + "(rate(payroll_model_duration_seconds_count{outcome=\"error\"$instanceFilter}[5m])) "
                                                + "/ clamp_min(sum by (plane, model) "
                                                + "(rate(payroll_model_duration_seconds_count{$instanceFilter}[5m])), 0.001)",
                                        "plane",
                                        "model"))),
                new Panel(
                        "model.failover",
                        "model",
                        "连接级切换",
                        "series",
                        "rate",
                        "首包失败后切备用模型",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "切换",
                                        "sum by (plane) (rate(payroll_model_failover_total{$instanceFilter}[5m]))",
                                        "plane"))),

                // ---------- 队列与配额 ----------
                new Panel(
                        "queue.depth",
                        "queue",
                        "执行器排队（pool）",
                        "series",
                        "count",
                        "各线程池等待任务数",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "排队",
                                        "sum by (pool) (payroll_executor_queue{$instanceFilter})",
                                        "pool"))),
                new Panel(
                        "queue.active",
                        "queue",
                        "执行器在途（pool）",
                        "series",
                        "count",
                        "各线程池执行中任务数",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "在途",
                                        "sum by (pool) (payroll_executor_active{$instanceFilter})",
                                        "pool"))),
                new Panel(
                        "queue.reject",
                        "queue",
                        "拒绝原因分布",
                        "series",
                        "rate",
                        "与对话页签一致，便于按容量视角查看",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "拒绝",
                                        "sum by (reason) (rate(payroll_chat_stream_rejected_total[5m]))",
                                        "reason"))),
                new Panel(
                        "queue.runtime",
                        "queue",
                        "runtime 预算",
                        "series",
                        "rate",
                        "runtime 提交预算耗尽",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "预算耗尽",
                                        "sum(rate(payroll_runtime_submit_budget_exhausted_total[5m]))"))),

                // ---------- 存储与任务 ----------
                new Panel(
                        "store.es.p95",
                        "storage",
                        "ES 客户端 P95（op）",
                        "series",
                        "seconds",
                        "按操作类型",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "P95",
                                        "histogram_quantile(0.95, sum by (le, op) "
                                                + "(rate(payroll_es_duration_seconds_bucket{$instanceFilter}[5m])))",
                                        "op"))),
                new Panel(
                        "store.db.calls",
                        "storage",
                        "Mapper 调用速率 Top 10",
                        "series",
                        "rate",
                        "按 statement 分组",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "速率",
                                        "topk(10, sum by (statement) "
                                                + "(rate(payroll_db_mapper_calls_total{$instanceFilter}[5m])))",
                                        "statement"))),
                new Panel(
                        "store.db.p95",
                        "storage",
                        "语句 P95 Top 10",
                        "ranking",
                        "seconds",
                        "摘要型分位数（非直方图），直接读取 quantile 标签",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "P95",
                                        "topk(10, payroll_db_statement_duration_seconds{quantile=\"0.95\"$instanceFilter})",
                                        "statement"))),
                new Panel(
                        "store.db.conn",
                        "storage",
                        "连接获取速率",
                        "series",
                        "rate",
                        "Hikari 连接获取次数",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "获取",
                                        "sum(rate(hikaricp_connections_acquire_seconds_count{$instanceFilter}[5m]))"))),
                new Panel(
                        "store.parse",
                        "storage",
                        "解析队列/失败",
                        "series",
                        "count",
                        "parser 工作池排队与失败原因",
                        true,
                        List.of(
                                PanelQuery.range("排队", "payroll_kb_parse_queue{$instanceFilter}"),
                                PanelQuery.range(
                                        "失败",
                                        "sum by (reason) (rate(payroll_kb_parse_failures_total{$instanceFilter}[5m]))",
                                        "reason"))),
                new Panel(
                        "store.ocr",
                        "storage",
                        "OCR 失败",
                        "series",
                        "rate",
                        "OCR 识别失败次数",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "失败",
                                        "sum(rate(payroll_kb_ocr_failures_total{$instanceFilter}[5m]))"))),
                new Panel(
                        "store.retention",
                        "storage",
                        "保留任务删除/跳过/耗时",
                        "series",
                        "rate",
                        "按表统计删除行数与批耗（平均）",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "删除行",
                                        "sum by (table) "
                                                + "(rate(payroll_retention_rows_total{action=\"deleted\"$instanceFilter}[5m]))",
                                        "table"),
                                PanelQuery.range(
                                        "跳过",
                                        "sum(rate(payroll_retention_skipped_total{$instanceFilter}[5m]))"),
                                PanelQuery.range(
                                        "平均批耗",
                                        "sum(rate(payroll_retention_duration_seconds_sum{$instanceFilter}[5m])) "
                                                + "/ clamp_min(sum(rate(payroll_retention_duration_seconds_count{$instanceFilter}[5m])), 0.001)"))),

                // ---------- 治理与启动 ----------
                new Panel(
                        "gov.readyz",
                        "governance",
                        "readyz 失败项",
                        "ranking",
                        "bool",
                        "实例就绪状态与失败组件",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "状态",
                                        "payroll_readyz_status{$modeFilter$instanceFilter}",
                                        "instance"),
                                PanelQuery.instant(
                                        "失败项",
                                        "payroll_readyz_failing{$modeFilter$instanceFilter}",
                                        "instance",
                                        "component"))),
                new Panel(
                        "gov.redis",
                        "governance",
                        "Redis 持久化",
                        "stat",
                        "bool",
                        "1 正常 / 0 异常",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "持久化",
                                        "min(payroll_redis_persistence_ok{$modeFilter$instanceFilter})"))),
                new Panel(
                        "gov.warmup",
                        "governance",
                        "预热结果",
                        "series",
                        "rate",
                        "启动预热成功/失败与平均耗时",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "结果",
                                        "sum by (result) (rate(payroll_agent_warmup_total{$instanceFilter}[5m]))",
                                        "result"),
                                PanelQuery.range(
                                        "平均耗时",
                                        "sum(rate(payroll_agent_warmup_duration_seconds_sum{$instanceFilter}[5m])) "
                                                + "/ clamp_min(sum(rate(payroll_agent_warmup_duration_seconds_count{$instanceFilter}[5m])), 0.001)"))),
                new Panel(
                        "gov.citation",
                        "governance",
                        "引用校验失败",
                        "series",
                        "rate",
                        "按 path 分组",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "失败",
                                        "sum by (path) (rate(payroll_kb_citation_invalid_total{$instanceFilter}[5m]))",
                                        "path"))),
                new Panel(
                        "gov.drift",
                        "governance",
                        "定义漂移",
                        "series",
                        "rate",
                        "按处理模式分组",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "漂移",
                                        "sum by (mode) (rate(payroll_agent_definition_drift_total{$instanceFilter}[5m]))",
                                        "mode"))),
                new Panel(
                        "gov.config",
                        "governance",
                        "配置失效",
                        "series",
                        "rate",
                        "跨节点配置失效广播",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "失效",
                                        "sum by (target, action) "
                                                + "(rate(payroll_config_invalidation_total{$instanceFilter}[5m]))",
                                        "target",
                                        "action"))),
                new Panel(
                        "gov.usage.dropped",
                        "governance",
                        "用量丢弃",
                        "stat",
                        "count",
                        "用量写入队列满导致丢弃的累计条数",
                        true,
                        List.of(
                                PanelQuery.instant(
                                        "丢弃", "sum(payroll_usage_dropped{$instanceFilter})"))),
                new Panel(
                        "gov.router",
                        "governance",
                        "语义路由",
                        "series",
                        "rate",
                        "原因分布与判定耗时 P95",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "原因",
                                        "sum by (reason) "
                                                + "(rate(payroll_router_semantic_reason_total{$instanceFilter}[5m]))",
                                        "reason"),
                                PanelQuery.range(
                                        "P95 耗时",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(payroll_router_semantic_latency_seconds_bucket{$instanceFilter}[5m])))"))),
                new Panel(
                        "gov.skill",
                        "governance",
                        "技能目录构建/缓存",
                        "series",
                        "seconds",
                        "目录构建 P95 与内容缓存命中率",
                        true,
                        List.of(
                                PanelQuery.range(
                                        "构建 P95",
                                        "histogram_quantile(0.95, sum by (le) "
                                                + "(rate(skill_catalog_build_duration_seconds_bucket{$instanceFilter}[5m])))"),
                                PanelQuery.range(
                                        "缓存命中率",
                                        "skill_content_cache_hit_ratio{$instanceFilter}"))));
    }
}
