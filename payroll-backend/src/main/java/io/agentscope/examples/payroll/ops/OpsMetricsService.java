package io.agentscope.examples.payroll.ops;

import com.fasterxml.jackson.databind.JsonNode;
import io.agentscope.examples.payroll.domain.OpsMetricsUnavailableException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import io.agentscope.examples.payroll.ops.OpsPanelCatalog.Group;
import io.agentscope.examples.payroll.ops.OpsPanelCatalog.Panel;
import io.agentscope.examples.payroll.ops.OpsPanelCatalog.PanelQuery;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 运行监控聚合：校验入参、绑定 PromQL、整形响应并做 5 秒成功缓存。
 *
 * <p>缓存只保留成功结果；故障期间不缓存，避免把 503 固化到下一个刷新周期。
 */
@Service
public class OpsMetricsService {

    private static final Logger log = LoggerFactory.getLogger(OpsMetricsService.class);
    private static final Duration CACHE_TTL = Duration.ofSeconds(5);
    private static final int CACHE_MAX_ENTRIES = 128;
    private static final Pattern INSTANCE_PATTERN =
            Pattern.compile("^[A-Za-z0-9._:\\-]{1,128}$");
    private static final int MAX_SERIES_PER_PANEL = 30;

    private final OpsMetricsProperties properties;
    private final OpsPrometheusClient client;
    private final OpsPanelCatalog catalog;
    private final Map<String, Cached> cache = new ConcurrentHashMap<>();

    public OpsMetricsService(
            OpsMetricsProperties properties, OpsPrometheusClient client, OpsPanelCatalog catalog) {
        this.properties = properties;
        this.client = client;
        this.catalog = catalog;
    }

    public CatalogResponse catalog() {
        requireEnabled();
        List<InstanceInfo> instances;
        try {
            instances = instances();
        } catch (RuntimeException e) {
            // 目录接口在数据源故障时仍要可用，前端才能渲染降级横幅与面板骨架。
            log.warn("[运行监控] 读取实例列表失败，目录降级为空列表：{}", e.getMessage());
            instances = List.of();
        }
        List<PanelMeta> panels =
                catalog.panels().stream()
                        .map(
                                panel ->
                                        new PanelMeta(
                                                panel.id(),
                                                panel.group(),
                                                panel.title(),
                                                panel.kind(),
                                                panel.unit(),
                                                panel.description(),
                                                panel.available()))
                        .toList();
        return new CatalogResponse(
                true,
                "prometheus",
                OpsPanelCatalog.RANGES,
                List.of(30, 60, 300, 0),
                catalog.groups(),
                panels,
                instances,
                OpsPanelCatalog.MODES);
    }

    public PanelsResponse panels(String group, String range, String instance, String mode) {
        requireEnabled();
        String normalizedGroup = validateGroup(group);
        String normalizedRange = validateRange(range);
        String normalizedMode = validateMode(mode);
        String normalizedInstance = validateInstance(instance);

        String cacheKey =
                normalizedGroup
                        + "|"
                        + normalizedRange
                        + "|"
                        + normalizedInstance
                        + "|"
                        + normalizedMode;
        Cached cached = cache.get(cacheKey);
        long now = System.currentTimeMillis();
        if (cached != null && cached.expiresAt() > now) {
            return cached.response();
        }

        Instant end = Instant.now();
        Instant start = end.minus(rangeDuration(normalizedRange));
        int step = stepSeconds(normalizedRange);
        List<PanelResult> results = new ArrayList<>();
        List<Panel> panels = catalog.panels(normalizedGroup);
        for (Panel panel : panels) {
            results.add(execute(panel, start, end, step, normalizedMode, normalizedInstance));
        }
        PanelsResponse response =
                new PanelsResponse(
                        end.toString(),
                        normalizedRange,
                        step,
                        normalizedGroup,
                        normalizedInstance,
                        normalizedMode,
                        results);
        store(cacheKey, response);
        return response;
    }

    public List<InstanceInfo> instances() {
        requireEnabled();
        JsonNode data = client.query("time() - max by (instance, job) (timestamp(up))");
        List<InstanceInfo> result = new ArrayList<>();
        for (JsonNode item : resultItems(data)) {
            String instance = item.path("metric").path("instance").asText("");
            if (instance.isBlank()) {
                continue;
            }
            String job = item.path("metric").path("job").asText(null);
            Double age = number(item.path("value").path(1));
            result.add(
                    new InstanceInfo(
                            instance,
                            job == null || job.isBlank() ? null : job,
                            age == null ? null : Math.max(0L, age.longValue())));
        }
        if (result.isEmpty()) {
            result.addAll(instancesFromLabelValues());
        }
        result.sort((a, b) -> a.instance().compareTo(b.instance()));
        return result;
    }

    private List<InstanceInfo> instancesFromLabelValues() {
        JsonNode data = client.labelValues("instance");
        if (data == null || !data.isArray()) {
            return List.of();
        }
        List<InstanceInfo> result = new ArrayList<>();
        for (JsonNode value : data) {
            String instance = value.asText("");
            if (!instance.isBlank()) {
                result.add(new InstanceInfo(instance, null, null));
            }
        }
        return result;
    }

    private PanelResult execute(
            Panel panel,
            Instant start,
            Instant end,
            int step,
            String mode,
            String instance) {
        if (!panel.available()) {
            return new PanelResult(
                    panel.id(),
                    panel.group(),
                    panel.title(),
                    panel.kind(),
                    panel.unit(),
                    panel.description(),
                    false,
                    "MISSING",
                    "指标未采集",
                    List.of(),
                    null);
        }
        List<SeriesResult> series = new ArrayList<>();
        Double value = null;
        boolean truncated = false;
        for (PanelQuery query : panel.queries()) {
            String expr = bind(query.expr(), mode, instance);
            JsonNode data =
                    query.instant()
                            ? client.query(expr)
                            : client.queryRange(expr, start, end, step);
            for (JsonNode item : resultItems(data)) {
                if (series.size() >= MAX_SERIES_PER_PANEL) {
                    truncated = true;
                    break;
                }
                List<Point> points = points(item, query.instant());
                if (points.size() > properties.maxPoints()) {
                    points = points.subList(points.size() - properties.maxPoints(), points.size());
                    truncated = true;
                }
                String label = label(item.path("metric"), query, panel);
                if (value == null && !points.isEmpty()) {
                    value = lastFinite(points);
                }
                if (!points.isEmpty()) {
                    series.add(new SeriesResult(label, points));
                }
            }
        }
        if (value == null && !series.isEmpty()) {
            value = lastFinite(series.get(0).points());
        }
        String status = series.isEmpty() ? "NO_DATA" : truncated ? "TRUNCATED" : "OK";
        return new PanelResult(
                panel.id(),
                panel.group(),
                panel.title(),
                panel.kind(),
                panel.unit(),
                panel.description(),
                true,
                status,
                series.isEmpty() ? "当前时间窗无数据" : null,
                series,
                value);
    }

    private static String bind(String expr, String mode, String instance) {
        String modeFilter = mode == null ? "" : ",deployment_mode=\"" + mode + "\"";
        String instanceFilter = instance == null ? "" : ",instance=\"" + instance + "\"";
        return expr.replace("$modeFilter", modeFilter).replace("$instanceFilter", instanceFilter);
    }

    private static List<Point> points(JsonNode item, boolean instant) {
        List<Point> points = new ArrayList<>();
        if (instant) {
            JsonNode value = item.path("value");
            if (value.isArray() && value.size() >= 2) {
                Double number = number(value.get(1));
                if (number != null) {
                    points.add(new Point(Math.round(value.get(0).asDouble() * 1000), number));
                }
            }
            return points;
        }
        JsonNode values = item.path("values");
        if (!values.isArray()) {
            return points;
        }
        for (JsonNode pair : values) {
            if (!pair.isArray() || pair.size() < 2) {
                continue;
            }
            Double number = number(pair.get(1));
            if (number == null) {
                continue;
            }
            points.add(new Point(Math.round(pair.get(0).asDouble() * 1000), number));
        }
        return points;
    }

    private static String label(JsonNode metric, PanelQuery query, Panel panel) {
        List<String> legends = query.legendLabels();
        if (legends.isEmpty()) {
            return query.label() == null || query.label().isBlank() ? panel.title() : query.label();
        }
        String joined = joinLegend(metric, legends);
        if (!joined.isBlank()) {
            return joined;
        }
        return query.label() == null || query.label().isBlank() ? panel.title() : query.label();
    }

    private static String joinLegend(JsonNode metric, List<String> legends) {
        List<String> values = new ArrayList<>();
        for (String legend : legends) {
            String value = metric.path(legend).asText("");
            if (!value.isBlank()) {
                values.add(value);
            }
        }
        return String.join(" / ", values);
    }

    private static Double lastFinite(List<Point> points) {
        for (int index = points.size() - 1; index >= 0; index--) {
            double value = points.get(index).value();
            if (Double.isFinite(value)) {
                return value;
            }
        }
        return null;
    }

    private static Double number(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        String raw = node.asText("");
        if (raw.isBlank()) {
            return null;
        }
        try {
            double parsed = Double.parseDouble(raw);
            return Double.isFinite(parsed) ? parsed : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Iterable<JsonNode> resultItems(JsonNode data) {
        JsonNode result = data == null ? null : data.get("result");
        return result != null && result.isArray() ? result : List.of();
    }

    private void store(String key, PanelsResponse response) {
        long now = System.currentTimeMillis();
        cache.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
        if (cache.size() >= CACHE_MAX_ENTRIES) {
            cache.clear();
        }
        cache.put(key, new Cached(now + CACHE_TTL.toMillis(), response));
    }

    private void requireEnabled() {
        if (!properties.enabled()) {
            throw new OpsMetricsUnavailableException("运行监控未启用");
        }
    }

    private static String validateGroup(String group) {
        if (group == null || group.isBlank()) {
            throw new IllegalArgumentException("缺少监控分组 group");
        }
        String value = group.trim();
        if (!OpsPanelCatalog.knownGroup(value)) {
            throw new PayrollNotFoundException("未知监控分组：" + value);
        }
        return value;
    }

    private static String validateRange(String range) {
        if (range == null || range.isBlank()) {
            return OpsPanelCatalog.DEFAULT_RANGE;
        }
        String value = range.trim();
        if (!OpsPanelCatalog.RANGES.contains(value)) {
            throw new IllegalArgumentException("不支持的时间范围：" + value);
        }
        return value;
    }

    private static String validateMode(String mode) {
        if (mode == null || mode.isBlank()) {
            return null;
        }
        String value = mode.trim();
        if (!OpsPanelCatalog.MODES.contains(value)) {
            throw new IllegalArgumentException("不支持的部署模式：" + value);
        }
        return value;
    }

    private String validateInstance(String instance) {
        if (instance == null || instance.isBlank()) {
            return null;
        }
        String value = instance.trim();
        if (!INSTANCE_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("实例名称不合法");
        }
        Set<String> known = new LinkedHashSet<>();
        for (InstanceInfo info : instances()) {
            known.add(info.instance());
        }
        if (!known.contains(value)) {
            throw new IllegalArgumentException("未知实例：" + value);
        }
        return value;
    }

    private static Duration rangeDuration(String range) {
        return switch (range) {
            case "15m" -> Duration.ofMinutes(15);
            case "6h" -> Duration.ofHours(6);
            case "24h" -> Duration.ofHours(24);
            case "7d" -> Duration.ofDays(7);
            default -> Duration.ofHours(1);
        };
    }

    private static int stepSeconds(String range) {
        return switch (range) {
            case "15m" -> 30;
            case "6h" -> 300;
            case "24h" -> 600;
            case "7d" -> 1800;
            default -> 60;
        };
    }

    public record CatalogResponse(
            boolean enabled,
            String source,
            List<String> ranges,
            List<Integer> refreshSeconds,
            List<Group> groups,
            List<PanelMeta> panels,
            List<InstanceInfo> instances,
            List<String> modes) {
    }

    public record PanelMeta(
            String id,
            String group,
            String title,
            String kind,
            String unit,
            String description,
            boolean available) {
    }

    public record InstanceInfo(String instance, String job, Long lastScrapeSecondsAgo) {
    }

    public record PanelsResponse(
            String generatedAt,
            String range,
            int step,
            String group,
            String instance,
            String mode,
            List<PanelResult> panels) {
    }

    public record PanelResult(
            String id,
            String group,
            String title,
            String kind,
            String unit,
            String description,
            boolean available,
            String status,
            String message,
            List<SeriesResult> series,
            Double value) {
    }

    public record SeriesResult(String label, List<Point> points) {
    }

    public record Point(long ts, double value) {
    }

    private record Cached(long expiresAt, PanelsResponse response) {
    }
}
