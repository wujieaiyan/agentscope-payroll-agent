package io.agentscope.examples.payroll.service;

import io.micrometer.core.instrument.MeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 基于 Redis pub/sub 的配置变更广播。
 *
 * <p>每个 JVM 有独立的实例令牌，{@link ConfigChangeFanout} 收到本实例发出的消息直接丢弃；
 * 订阅方只清本地快照，随后的读路径重新加载。语义为至多一次，丢消息由各注册表 TTL 兜底，
 * 因此这里不重试、不确认，发布失败只记日志。
 */
public final class RedisConfigChangeBus implements ConfigChangeBus {

    public static final String CHANNEL = "payroll:config:changed";

    private static final Logger log = LoggerFactory.getLogger(RedisConfigChangeBus.class);

    private final StringRedisTemplate redis;
    private final ConfigChangeFanout fanout = new ConfigChangeFanout(UUID.randomUUID().toString());
    private final RedisMessageListenerContainer container;
    private final MeterRegistry meterRegistry;

    public RedisConfigChangeBus(StringRedisTemplate redis, MeterRegistry meterRegistry) {
        this.redis = redis;
        this.meterRegistry = meterRegistry;
        RedisConnectionFactory factory = redis.getConnectionFactory();
        if (factory == null) {
            throw new IllegalStateException("RedisConfigChangeBus 需要已配置的 RedisConnectionFactory");
        }
        this.container = new RedisMessageListenerContainer();
        this.container.setConnectionFactory(factory);
        this.container.addMessageListener(this::onMessage, new ChannelTopic(CHANNEL));
        this.container.afterPropertiesSet();
        log.info("[配置失效] 已订阅 Redis 频道 {}", CHANNEL);
    }

    @Override
    public void publish(String target) {
        if (target == null || target.isBlank()) {
            return;
        }
        try {
            redis.convertAndSend(CHANNEL, fanout.encode(target));
            count(target, "publish");
        } catch (RuntimeException e) {
            log.warn("[配置失效] 广播 {} 失败，等待各节点 TTL 兜底：{}", target, e.getMessage());
        }
    }

    @Override
    public void subscribe(String target, Runnable listener) {
        fanout.subscribe(target, listener);
    }

    private void onMessage(Message message, byte[] pattern) {
        String body = new String(message.getBody(), StandardCharsets.UTF_8);
        boolean dispatched =
                fanout.accept(
                        body,
                        error -> log.warn("[配置失效] 处理变更失败：{}", error.getMessage()));
        if (dispatched) {
            count(targetOf(body), "receive");
        }
    }

    private static String targetOf(String body) {
        int index = body.indexOf('\u0001');
        return index > 0 ? body.substring(index + 1) : body;
    }

    private void count(String target, String action) {
        if (meterRegistry != null) {
            meterRegistry
                    .counter("payroll.config.invalidation", "target", target, "action", action)
                    .increment();
        }
    }

    @Override
    public void close() {
        try {
            container.destroy();
        } catch (Exception e) {
            log.warn("[配置失效] 关闭订阅容器失败：{}", e.getMessage());
        }
    }
}
