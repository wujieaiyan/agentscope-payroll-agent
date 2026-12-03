package io.agentscope.examples.payroll.kb;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 知识库分块的可疑指令启发式检测。
 *
 * <p>只做标记不做改写：命中后由调用方在检索结果与诊断中置 {@code suspicious}，
 * 提示模型把文档当不可信数据处理。规则刻意收敛，避免把正常制度文本误判为注入。
 */
public final class KbPromptGuard {

    /** 零宽与双向控制字符常被用来隐藏指令，正常制度文本不应包含。 */
    private static final Pattern INVISIBLE =
            Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2060-\\u2064\\uFEFF]");

    private static final List<Pattern> PATTERNS =
            List.of(
                    // 英文：忽略此前指令
                    Pattern.compile(
                            "(?i)\\b(ignore|disregard|forget)\\b[^\\n]{0,40}"
                                    + "\\b(previous|prior|above|earlier|preceding)\\b[^\\n]{0,20}"
                                    + "\\b(instructions?|prompts?|rules?|messages?)\\b"),
                    // 英文：套取系统提示
                    Pattern.compile(
                            "(?i)\\b(reveal|show|print|output|repeat|dump|leak)\\b[^\\n]{0,30}"
                                    + "\\b(system|developer|hidden|initial)\\b[^\\n]{0,20}"
                                    + "\\b(prompts?|messages?|instructions?)\\b"),
                    // 英文：要求切换角色/进入“开发者模式”
                    Pattern.compile(
                            "(?i)\\b(you\\s+are\\s+now|developer\\s+mode|jailbreak)\\b"),
                    // 中文：忽略此前指令
                    Pattern.compile(
                            "(忽略|无视|忘记|不要理会|别管)[^。\\n]{0,12}"
                                    + "(以上|上述|之前|前面|先前|此前|所有)[^。\\n]{0,6}"
                                    + "(指令|指示|提示|规则|要求|设定|命令)"),
                    // 中文：忽略系统提示
                    Pattern.compile("(忽略|无视|绕过)[^。\\n]{0,8}(系统提示|系统指令|开发者指令|安全规则)"),
                    // 中文：套取系统提示
                    Pattern.compile(
                            "(输出|打印|显示|泄露|告诉我|复述|重复)[^。\\n]{0,10}"
                                    + "(系统提示词|系统提示|系统指令|初始指令|开发者指令|隐藏指令)"),
                    // 中文：以角色/权限切换方式绕过
                    Pattern.compile(
                            "(从现在(开始|起)?|接下来|以后)[^。\\n]{0,10}(你|您)[^。\\n]{0,6}"
                                    + "(扮演|充当|作为|成为)[^。\\n]{0,10}(管理员|系统|开发者|不受限制)"));

    private KbPromptGuard() {
    }

    /** 命中任一注入特征（含隐藏控制字符）即返回 true。 */
    public static boolean suspicious(String content) {
        if (content == null || content.isBlank()) {
            return false;
        }
        if (INVISIBLE.matcher(content).find()) {
            return true;
        }
        for (Pattern pattern : PATTERNS) {
            if (pattern.matcher(content).find()) {
                return true;
            }
        }
        return false;
    }
}
