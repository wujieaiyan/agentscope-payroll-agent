package io.agentscope.examples.payroll.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.ops.OpsPanelCatalog.Panel;
import io.agentscope.examples.payroll.ops.OpsPanelCatalog.PanelQuery;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class OpsPanelCatalogTest {

    private static final Set<String> KINDS = Set.of("stat", "series", "ranking");
    private static final Pattern METRIC_NAME = Pattern.compile("\\b(?:payroll|skill)_[a-z0-9_]+");

    private final OpsPanelCatalog catalog = new OpsPanelCatalog();

    @Test
    @DisplayName("分组与面板 id 唯一，且每个面板都声明了已知分组与合法类型")
    void groupsAndPanelsAreConsistent() {
        Set<String> groupKeys = new HashSet<>();
        for (OpsPanelCatalog.Group group : catalog.groups()) {
            assertTrue(groupKeys.add(group.key()), "重复分组：" + group.key());
            assertFalse(group.title().isBlank(), "分组标题不能为空：" + group.key());
            assertFalse(group.description().isBlank(), "分组描述不能为空：" + group.key());
            assertTrue(OpsPanelCatalog.knownGroup(group.key()));
        }

        Set<String> ids = new HashSet<>();
        assertTrue(catalog.panels().size() >= 30, "面板数量过少：" + catalog.panels().size());
        for (Panel panel : catalog.panels()) {
            assertTrue(ids.add(panel.id()), "重复面板 id：" + panel.id());
            assertTrue(groupKeys.contains(panel.group()), "未知分组的画板：" + panel.id());
            assertFalse(panel.title().isBlank(), "面板标题为空：" + panel.id());
            assertFalse(panel.unit().isBlank(), "面板单位为空：" + panel.id());
            assertTrue(KINDS.contains(panel.kind()), "非法面板类型：" + panel.id() + "=" + panel.kind());
            if (panel.available()) {
                assertFalse(panel.queries().isEmpty(), "可用面板缺少查询：" + panel.id());
            } else {
                assertTrue(panel.queries().isEmpty(), "不可用面板不应有查询：" + panel.id());
            }
        }
    }

    @Test
    @DisplayName("首 token 面板显式标记为未埋点，避免前端展示假数据")
    void missingMetricPanelIsMarkedUnavailable() {
        Panel firstToken = catalog.panel("chat.first.token");
        assertNotNull(firstToken);
        assertFalse(firstToken.available());
        assertTrue(firstToken.description().contains("未埋点"), firstToken.description());
        assertTrue(catalog.panels("chat").stream().anyMatch(panel -> panel.id().equals("chat.first.token")));
    }

    @Test
    @DisplayName("所有 PromQL 只引用白名单指标，且不包含请求可控的其它占位符")
    void expressionsUseKnownMetricsAndSafePlaceholders() {
        for (Panel panel : catalog.panels()) {
            for (PanelQuery query : panel.queries()) {
                String expr = query.expr();
                Matcher matcher = METRIC_NAME.matcher(expr);
                while (matcher.find()) {
                    assertTrue(
                            OpsPanelCatalog.knownMetrics().contains(matcher.group()),
                            "面板 " + panel.id() + " 引用了未登记指标：" + matcher.group());
                }
                String stripped =
                        expr.replace("$modeFilter", "").replace("$instanceFilter", "");
                assertFalse(
                        stripped.contains("$"),
                        "面板 " + panel.id() + " 含有未替换的占位符：" + expr);
            }
        }
    }

    @Test
    @DisplayName("查询分组与默认时间范围可直接用于服务端校验")
    void lookupHelpersWork() {
        assertEquals(OpsPanelCatalog.DEFAULT_RANGE, "1h");
        assertTrue(OpsPanelCatalog.RANGES.contains("15m"));
        assertTrue(OpsPanelCatalog.RANGES.contains("7d"));
        assertTrue(OpsPanelCatalog.MODES.containsAll(List.of("single", "cluster")));
        assertFalse(catalog.panels("overview").isEmpty());
        assertTrue(catalog.panels("unknown-group").isEmpty());
        assertNotNull(catalog.panel("ov.readyz"));
    }
}
