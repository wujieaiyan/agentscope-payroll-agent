package io.agentscope.examples.payroll.prompt;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

/** 提示词覆盖用到的 SHA-256 小工具；只服务本包，避免为几行摘要再拉一个通用加密模块。 */
final class PromptHashes {

    private PromptHashes() {
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JVM 缺少 SHA-256", e);
        }
    }

    /** 快照指纹：键排序后拼「键 + 正文摘要」，任何键增删或正文变化都会换一个值。 */
    static String snapshotFingerprint(Map<String, String> snapshot) {
        StringBuilder canonical = new StringBuilder();
        for (Map.Entry<String, String> entry : new TreeMap<>(snapshot).entrySet()) {
            canonical.append(entry.getKey())
                    .append('\n')
                    .append(sha256Hex(entry.getValue()))
                    .append('\n');
        }
        return sha256Hex(canonical.toString());
    }
}
