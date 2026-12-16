package io.agentscope.examples.payroll.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongPredicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 进程内会话运行实例缓存：按最近访问淘汰空闲与超额的条目，正在生成的会话不参与淘汰。
 *
 * <p>淘汰按 {@code evict-interval-seconds} 限频，并为超额淘汰只挑选最旧的一小批候选，避免每次访问
 * 都做全表排序。
 */
final class ChatInstanceCache {

    private static final Logger log = LoggerFactory.getLogger(ChatInstanceCache.class);
    /** 超额淘汰多留几个候选，避免 busy 会话占位导致一轮淘汰不足额。 */
    private static final int EVICT_CANDIDATE_SLACK = 8;

    private final PayrollChatFactory chatFactory;
    private final int maxCachedChats;
    private final long cacheIdleMillis;
    private final long evictIntervalMillis;
    private final LongPredicate busy;
    private final Map<Long, CachedChat> chats = new ConcurrentHashMap<>();
    private volatile long lastEvictAt;

    ChatInstanceCache(
            PayrollChatFactory chatFactory,
            int maxCachedChats,
            long cacheIdleMillis,
            long evictIntervalMillis,
            LongPredicate busy) {
        this.chatFactory = chatFactory;
        this.maxCachedChats = maxCachedChats;
        this.cacheIdleMillis = cacheIdleMillis;
        this.evictIntervalMillis = evictIntervalMillis;
        this.busy = busy;
    }

    PayrollChat getOrCreate(long userId, long sessionId) {
        long now = System.currentTimeMillis();
        CachedChat cached =
                chats.compute(
                        sessionId,
                        (key, existing) ->
                                existing == null
                                        ? new CachedChat(chatFactory.create(key, userId), now)
                                        : existing.touch(now));
        evict(now);
        return cached.chat();
    }

    PayrollChat chat(long sessionId) {
        CachedChat cached = chats.get(sessionId);
        return cached == null ? null : cached.chat();
    }

    void remove(long sessionId) {
        CachedChat cached = chats.remove(sessionId);
        if (cached != null) {
            close(sessionId, cached.chat());
        }
    }

    int size() {
        return chats.size();
    }

    void closeAll() {
        new ArrayList<>(chats.keySet()).forEach(this::remove);
    }

    private void evict(long now) {
        int excess = chats.size() - maxCachedChats;
        if (excess <= 0
                && (cacheIdleMillis == Long.MAX_VALUE
                        || now - lastEvictAt < evictIntervalMillis)) {
            // 未超额时只在空闲淘汰节拍到来时扫描；超额立即处理，避免缓存持续膨胀。
            return;
        }
        lastEvictAt = now;
        int limit = Math.max(0, excess) + EVICT_CANDIDATE_SLACK;
        // 大顶堆按 lastAccess 保留最旧的 limit 个非 busy 候选。
        PriorityQueue<Map.Entry<Long, CachedChat>> oldest =
                new PriorityQueue<>(
                        limit,
                        Comparator.comparingLong(
                                        (Map.Entry<Long, CachedChat> entry) ->
                                                entry.getValue().lastAccess())
                                .reversed());
        for (Map.Entry<Long, CachedChat> entry : chats.entrySet()) {
            if (busy.test(entry.getKey())) {
                continue;
            }
            if (oldest.size() < limit) {
                oldest.offer(entry);
            } else if (entry.getValue().lastAccess() < oldest.peek().getValue().lastAccess()) {
                oldest.poll();
                oldest.offer(entry);
            }
        }
        List<Map.Entry<Long, CachedChat>> candidates = new ArrayList<>(oldest);
        candidates.sort(Comparator.comparingLong(entry -> entry.getValue().lastAccess()));
        boolean idleEnabled = cacheIdleMillis != Long.MAX_VALUE;
        for (Map.Entry<Long, CachedChat> entry : candidates) {
            boolean idle = idleEnabled && now - entry.getValue().lastAccess() > cacheIdleMillis;
            if (!idle && excess <= 0) {
                continue;
            }
            if (chats.remove(entry.getKey(), entry.getValue())) {
                close(entry.getKey(), entry.getValue().chat());
                excess--;
            }
        }
    }

    private static void close(long sessionId, PayrollChat chat) {
        try {
            chat.close();
        } catch (RuntimeException e) {
            log.warn("[会话] 关闭对话实例失败：sessionId={}，原因={}", sessionId, e.getMessage());
        }
    }

    private static final class CachedChat {

        private final PayrollChat chat;
        private volatile long lastAccess;

        private CachedChat(PayrollChat chat, long lastAccess) {
            this.chat = chat;
            this.lastAccess = lastAccess;
        }

        private PayrollChat chat() {
            return chat;
        }

        private long lastAccess() {
            return lastAccess;
        }

        private CachedChat touch(long now) {
            lastAccess = now;
            return this;
        }
    }
}
