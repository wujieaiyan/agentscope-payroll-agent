package io.agentscope.examples.payroll.service;

import io.agentscope.examples.payroll.support.JsonSupport;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 轮次事件负载限长：超限时截断文本增量或降级为标量字段，避免撑爆 Stream 与 SSE 连接。 */
final class TurnEventPayloadLimiter {

    private static final Logger log = LoggerFactory.getLogger(TurnEventPayloadLimiter.class);
    private static final int MAX_EVENT_BYTES = 64 * 1024;

    private TurnEventPayloadLimiter() {}

    /**
     * 限制单条事件的序列化大小。常见超限来源是超长文本增量：
     * 先按 3/4 递减截断文本字段，仍超限则只保留标量字段并附截断标记，
     * 保证事件仍是合法 JSON、前端可继续拼接并最终以落库消息为准。
     */
    static Map<String, Object> limit(String turnId, String event, Map<String, Object> data) {
        return limit(turnId, event, data, null);
    }

    /** 同上，并回写最终负载字节数供指标采样，避免调用方为统计再序列化一次。 */
    static Map<String, Object> limit(
            String turnId, String event, Map<String, Object> data, int[] sizeOut) {
        if (data == null || data.isEmpty()) {
            return data;
        }
        int originalBytes = utf8Length(JsonSupport.toJson(data));
        if (originalBytes <= MAX_EVENT_BYTES) {
            if (sizeOut != null) {
                sizeOut[0] = originalBytes;
            }
            return data;
        }
        Map<String, Object> capped = new LinkedHashMap<>(data);
        for (String key : List.of("text", "reply", "args", "message")) {
            Object value = capped.get(key);
            if (!(value instanceof String text) || text.isEmpty()) {
                continue;
            }
            String current = text;
            while (!current.isEmpty()
                    && utf8Length(JsonSupport.toJson(capped)) > MAX_EVENT_BYTES) {
                current = current.substring(0, current.length() * 3 / 4);
                capped.put(key, current);
            }
            if (utf8Length(JsonSupport.toJson(capped)) <= MAX_EVENT_BYTES) {
                break;
            }
        }
        if (utf8Length(JsonSupport.toJson(capped)) <= MAX_EVENT_BYTES) {
            capped.put("truncated", true);
            if (sizeOut != null) {
                sizeOut[0] = utf8Length(JsonSupport.toJson(capped));
            }
            log.warn(
                    "[轮次] 事件负载超限，已截断文本字段：turnId={}，event={}，原始字节={}",
                    turnId,
                    event,
                    originalBytes);
            return capped;
        }
        Map<String, Object> minimal = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : data.entrySet()) {
            Object value = entry.getValue();
            if (value == null || value instanceof Number || value instanceof Boolean) {
                minimal.put(entry.getKey(), value);
            } else if (value instanceof String text) {
                minimal.put(entry.getKey(), text.substring(0, Math.min(text.length(), 256)));
            }
        }
        minimal.put("truncated", true);
        minimal.put("dropped_bytes", originalBytes);
        if (sizeOut != null) {
            sizeOut[0] = utf8Length(JsonSupport.toJson(minimal));
        }
        log.warn(
                "[轮次] 事件负载超限，仅保留标量字段：turnId={}，event={}，原始字节={}",
                turnId,
                event,
                originalBytes);
        return minimal;
    }

    private static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(StandardCharsets.UTF_8).length;
    }
}
