package io.agentscope.examples.payroll.service;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 配置变更消息的编解码与本地分发。
 *
 * <p>消息体为「实例令牌 + 分隔符 + 目标 dataId」。收到本实例自己发出的消息直接丢弃：写节点
 * 已在持久化路径里更新了缓存，再自我失效可能读到 Nacos 客户端尚未刷新的旧快照。
 * 订阅方只清缓存，不做主动重载，因此即使消息乱序也不会写入错误内容。
 */
final class ConfigChangeFanout {

    private static final char SEPARATOR = '\u0001';

    private final String instanceId;
    private final Map<String, List<Runnable>> listeners = new ConcurrentHashMap<>();

    ConfigChangeFanout(String instanceId) {
        this.instanceId = instanceId;
    }

    String encode(String target) {
        return instanceId + SEPARATOR + target;
    }

    void subscribe(String target, Runnable listener) {
        if (target == null || target.isBlank() || listener == null) {
            return;
        }
        listeners.computeIfAbsent(target, key -> new CopyOnWriteArrayList<>()).add(listener);
    }

    /** 解析并分发一条消息；返回 true 表示命中了本地监听器。 */
    boolean accept(String body, Consumer<RuntimeException> onError) {
        if (body == null) {
            return false;
        }
        int index = body.indexOf(SEPARATOR);
        if (index <= 0) {
            return false;
        }
        if (instanceId.equals(body.substring(0, index))) {
            return false;
        }
        List<Runnable> targetListeners = listeners.get(body.substring(index + 1));
        if (targetListeners == null || targetListeners.isEmpty()) {
            return false;
        }
        for (Runnable listener : targetListeners) {
            try {
                listener.run();
            } catch (RuntimeException e) {
                if (onError != null) {
                    onError.accept(e);
                }
            }
        }
        return true;
    }
}
