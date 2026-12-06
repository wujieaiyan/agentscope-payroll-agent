package io.agentscope.examples.payroll.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.examples.payroll.domain.IdentitySnapshot;
import io.agentscope.examples.payroll.prompt.PromptLibrary;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 身份问答确定性路径（L0）：只读取可信身份快照，不调用模型、不读写答案缓存、不触发知识库。
 *
 * <p>词表随包发布在 {@code router/identity-intents.json}；命中前先做归一化（去空白与标点、
 * 小写、长度上限），含薪酬类词汇的问题一律判为薪酬问题，交给后续路由。
 */
public final class IdentityResponder {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String INTENTS = "router/identity-intents.json";
    private static final int DEFAULT_MAX_LENGTH = 24;
    private static final Pattern SECTION = Pattern.compile("^(BOUND|UNBOUND|SYSTEM):[ \\t]*$");
    private static final Pattern NOISE = Pattern.compile("[\\p{P}\\p{S}\\s]+");

    private static final Rules RULES = loadRules();
    private static volatile Map<String, String> templates;
    private static volatile String contextTemplate;

    private IdentityResponder() {}

    /** 命中身份意图时用快照渲染固定文案；无快照（CLI/评测）不猜测身份。 */
    public static Optional<String> answer(String question, IdentitySnapshot snapshot) {
        if (snapshot == null || !matches(question)) {
            return Optional.empty();
        }
        String template = templates().get(templateKey(snapshot));
        if (template == null || template.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(render(template, snapshot));
    }

    /** 每轮注入的用户消息身份块；没有快照时返回空串，保持旧链路逐字不变。 */
    public static String contextBlock(IdentitySnapshot snapshot) {
        if (snapshot == null) {
            return "";
        }
        String template = contextTemplate();
        if (template.isBlank()) {
            return "";
        }
        String employeeLine =
                snapshot.bound()
                        ? snapshot.employeeName()
                                + "（"
                                + snapshot.employeeId()
                                + "）"
                                + (snapshot.employeeDepartment().isBlank()
                                        ? ""
                                        : "，部门 " + snapshot.employeeDepartment())
                        : "未关联";
        return template.replace("{username}", accountOf(snapshot))
                .replace("{display_name}", displayOf(snapshot))
                .replace("{role_name}", roleOf(snapshot))
                .replace("{employee_line}", employeeLine)
                .trim();
    }

    static boolean matches(String question) {
        String text = normalize(question);
        if (text.isEmpty() || text.codePointCount(0, text.length()) > RULES.maxLength()) {
            return false;
        }
        for (String word : RULES.exclude()) {
            if (text.contains(word)) {
                return false;
            }
        }
        for (String phrase : RULES.exact()) {
            if (text.equals(phrase)) {
                return true;
            }
        }
        for (String phrase : RULES.contains()) {
            if (text.contains(phrase)) {
                return true;
            }
        }
        return false;
    }

    /** 去空白、标点与符号并转小写；词表在加载时用同一规则归一，保证两侧可比。 */
    static String normalize(String question) {
        if (question == null) {
            return "";
        }
        return NOISE.matcher(question.toLowerCase(Locale.ROOT)).replaceAll("");
    }

    private static String templateKey(IdentitySnapshot snapshot) {
        if ("system".equalsIgnoreCase(snapshot.username())) {
            return "SYSTEM";
        }
        return snapshot.bound() ? "BOUND" : "UNBOUND";
    }

    private static String render(String template, IdentitySnapshot snapshot) {
        return template.replace("{display_name}", displayOf(snapshot))
                .replace("{username}", accountOf(snapshot))
                .replace("{role_name}", roleOf(snapshot))
                .replace("{employee_name}", snapshot.employeeName())
                .replace("{employee_id}", snapshot.employeeId())
                .replace(
                        "{employee_department}",
                        snapshot.employeeDepartment().isBlank()
                                ? "未登记"
                                : snapshot.employeeDepartment())
                .trim();
    }

    private static String displayOf(IdentitySnapshot snapshot) {
        return snapshot.displayName().isBlank() ? accountOf(snapshot) : snapshot.displayName();
    }

    private static String accountOf(IdentitySnapshot snapshot) {
        return snapshot.username().isBlank() ? "未提供账号" : snapshot.username();
    }

    private static String roleOf(IdentitySnapshot snapshot) {
        if (!snapshot.roleName().isBlank()) {
            return snapshot.roleName();
        }
        return snapshot.roleCode().isBlank() ? "未分配角色" : snapshot.roleCode();
    }

    private static Map<String, String> templates() {
        Map<String, String> loaded = templates;
        if (loaded != null) {
            return loaded;
        }
        synchronized (IdentityResponder.class) {
            if (templates == null) {
                templates = parseTemplates(PromptLibrary.get("identity-answer"));
            }
            return templates;
        }
    }

    private static String contextTemplate() {
        String loaded = contextTemplate;
        if (loaded != null) {
            return loaded;
        }
        synchronized (IdentityResponder.class) {
            if (contextTemplate == null) {
                contextTemplate = PromptLibrary.get("identity-context").trim();
            }
            return contextTemplate;
        }
    }

    static Map<String, String> parseTemplates(String text) {
        Map<String, String> result = new HashMap<>();
        String current = null;
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            Matcher matcher = SECTION.matcher(line.trim());
            if (matcher.matches()) {
                if (current != null) {
                    result.put(current, body.toString().trim());
                }
                current = matcher.group(1);
                body.setLength(0);
            } else if (current != null) {
                body.append(line).append('\n');
            }
        }
        if (current != null) {
            result.put(current, body.toString().trim());
        }
        for (String key : List.of("BOUND", "UNBOUND", "SYSTEM")) {
            if (result.getOrDefault(key, "").isBlank()) {
                throw new IllegalStateException("身份答复模板缺少段落：" + key);
            }
        }
        return Map.copyOf(result);
    }

    private static Rules loadRules() {
        try (InputStream in =
                IdentityResponder.class.getClassLoader().getResourceAsStream(INTENTS)) {
            if (in == null) {
                throw new IllegalStateException("身份意图词表缺失：" + INTENTS);
            }
            return parseRules(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("读取身份意图词表失败：" + INTENTS, e);
        }
    }

    static Rules parseRules(String json) {
        JsonNode root;
        try {
            root = JSON.readTree(json);
        } catch (IOException e) {
            throw new IllegalArgumentException("身份词表不是合法 JSON：" + e.getMessage(), e);
        }
        if (root == null) {
            throw new IllegalArgumentException("身份词表为空");
        }
        int maxLength = root.path("max_length").asInt(DEFAULT_MAX_LENGTH);
        List<String> exact = phrases(root.path("exact"));
        List<String> contains = phrases(root.path("contains"));
        List<String> exclude = phrases(root.path("exclude"));
        if (contains.isEmpty() && exact.isEmpty()) {
            throw new IllegalArgumentException("身份词表缺少触发词");
        }
        return new Rules(
                maxLength > 0 ? maxLength : DEFAULT_MAX_LENGTH, exact, contains, exclude);
    }

    private static List<String> phrases(JsonNode nodes) {
        List<String> result = new ArrayList<>();
        for (JsonNode node : nodes) {
            String text = normalize(node.asText(""));
            if (!text.isEmpty()) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    record Rules(int maxLength, List<String> exact, List<String> contains, List<String> exclude) {}
}
