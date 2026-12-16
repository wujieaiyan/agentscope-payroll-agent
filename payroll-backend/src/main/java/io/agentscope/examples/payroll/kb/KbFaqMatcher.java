package io.agentscope.examples.payroll.kb;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** FAQ 词条规范化、哈希与模糊相似度（纯函数，无 IO）。 */
public final class KbFaqMatcher {

    private static final Pattern SPACES = Pattern.compile("[\\s\\p{Z}]+");
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private KbFaqMatcher() {}

    /** 规范化：NFKC + 小写 + 折叠空白 + 剥离首尾空白与标点。 */
    public static String normalize(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String value = Normalizer.normalize(text, Normalizer.Form.NFKC);
        value = value.toLowerCase(Locale.ROOT);
        value = SPACES.matcher(value).replaceAll(" ").trim();
        return stripEdgePunctuation(value);
    }

    private static String stripEdgePunctuation(String value) {
        int start = 0;
        int end = value.length();
        while (start < end) {
            int cp = value.codePointAt(start);
            if (!isEdgeStrippable(cp)) {
                break;
            }
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = value.codePointBefore(end);
            if (!isEdgeStrippable(cp)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return value.substring(start, end).trim();
    }

    private static boolean isEdgeStrippable(int codePoint) {
        if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) {
            return true;
        }
        return switch (Character.getType(codePoint)) {
            case Character.CONNECTOR_PUNCTUATION,
                    Character.DASH_PUNCTUATION,
                    Character.START_PUNCTUATION,
                    Character.END_PUNCTUATION,
                    Character.INITIAL_QUOTE_PUNCTUATION,
                    Character.FINAL_QUOTE_PUNCTUATION,
                    Character.OTHER_PUNCTUATION -> true;
            default -> false;
        };
    }

    /** 规范化文本的 SHA-256 小写十六进制摘要。 */
    public static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            char[] out = new char[bytes.length * 2];
            for (int i = 0; i < bytes.length; i++) {
                int v = bytes[i] & 0xff;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0f];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /** 按码点取相邻二元组；单字符文本返回自身单元素集合。 */
    public static Set<String> bigrams(String normalized) {
        Set<String> result = new LinkedHashSet<>();
        if (normalized == null || normalized.isEmpty()) {
            return result;
        }
        int[] codePoints = normalized.codePoints().toArray();
        if (codePoints.length == 1) {
            result.add(new String(codePoints, 0, 1));
            return result;
        }
        for (int i = 0; i < codePoints.length - 1; i++) {
            result.add(new String(codePoints, i, 2));
        }
        return result;
    }

    /** Dice 系数：2 * |A ∩ B| / (|A| + |B|)；任一为空返回 0。 */
    public static double dice(Set<String> left, Set<String> right) {
        if (left == null
                || right == null
                || left.isEmpty()
                || right.isEmpty()) {
            return 0.0;
        }
        Set<String> smaller = left.size() <= right.size() ? left : right;
        Set<String> larger = smaller == left ? right : left;
        int common = 0;
        for (String gram : smaller) {
            if (larger.contains(gram)) {
                common++;
            }
        }
        return (2.0 * common) / (left.size() + right.size());
    }
}
