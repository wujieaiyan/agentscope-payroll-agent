package io.agentscope.examples.payroll.service;

import io.agentscope.examples.payroll.config.DeploymentMode;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * 管理面写锁：Nacos 文档「读 → 改 → 发布」不是 CAS，多副本并发保存会静默丢更新，
 * 因此写前按目标文档抢一把 Redis 锁，锁内再重读与校验 revision。
 *
 * <p>与 {@link TurnLeaseService} 同一套语义：令牌校验释放，cluster 模式不回退进程内实现，
 * single 模式允许降级。写操作是毫秒级，不设心跳，TTL 就是崩溃后的最长阻塞时间。
 *
 * <p>同一线程对同一目标的重入直接放行（如技能 create → save），由最外层负责真正加锁与释放；
 * 不同目标不嵌套加锁，避免跨线程死锁。
 */
public final class AdminWriteLock {

    private static final Logger log = LoggerFactory.getLogger(AdminWriteLock.class);
    private static final String KEY_PREFIX = "payroll:admin:lock:";
    private static final long POLL_MILLIS = 50L;
    private static final RedisScript<Long> RELEASE_SCRIPT =
            new DefaultRedisScript<>(
                    "if redis.call('get', KEYS[1]) == ARGV[1] then "
                            + "return redis.call('del', KEYS[1]) else return 0 end",
                    Long.class);

    private final StringRedisTemplate redis;
    private final DeploymentMode mode;
    private final Duration ttl;
    private final Duration wait;
    private final ThreadLocal<Set<String>> held = ThreadLocal.withInitial(HashSet::new);

    public AdminWriteLock(
            StringRedisTemplate redis, DeploymentMode mode, int ttlSeconds, long waitMillis) {
        this.redis = redis;
        this.mode = mode == null ? DeploymentMode.SINGLE : mode;
        if (this.mode.cluster() && redis == null) {
            throw new IllegalStateException("cluster 模式必须配置 Redis：管理面写锁不再回退进程内实现");
        }
        this.ttl = Duration.ofSeconds(Math.max(5, ttlSeconds));
        this.wait = Duration.ofMillis(Math.max(0L, waitMillis));
    }

    /** 无 Redis 时的进程内实现，供测试与单机部署使用（单机由各注册表的 synchronized 保证互斥）。 */
    public static AdminWriteLock disabled() {
        return new AdminWriteLock(null, DeploymentMode.SINGLE, 30, 0L);
    }

    public <T> T call(String target, Supplier<T> action) {
        if (held.get().contains(target)) {
            return action.get();
        }
        if (redis == null) {
            return action.get();
        }
        String redisKey = KEY_PREFIX + target;
        String token = UUID.randomUUID().toString();
        acquire(redisKey, token);
        held.get().add(target);
        try {
            return action.get();
        } finally {
            held.get().remove(target);
            if (held.get().isEmpty()) {
                held.remove();
            }
            release(redisKey, token);
        }
    }

    public void run(String target, Runnable action) {
        call(
                target,
                () -> {
                    action.run();
                    return null;
                });
    }

    private void acquire(String redisKey, String token) {
        long deadline = System.currentTimeMillis() + wait.toMillis();
        while (true) {
            boolean acquired;
            try {
                acquired =
                        Boolean.TRUE.equals(
                                redis.opsForValue().setIfAbsent(redisKey, token, ttl));
            } catch (RuntimeException e) {
                if (mode.cluster()) {
                    throw new PayrollUnavailableException("管理面写锁不可用，请稍后重试", e);
                }
                log.warn("[管理面] Redis 写锁不可用，降级为进程内互斥：{}", e.getMessage());
                return;
            }
            if (acquired) {
                return;
            }
            if (System.currentTimeMillis() >= deadline) {
                throw new PayrollConflictException("配置正在被其他实例修改，请稍后重试");
            }
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new PayrollConflictException("等待管理面写锁被中断，请重试");
            }
        }
    }

    private void release(String redisKey, String token) {
        try {
            redis.execute(RELEASE_SCRIPT, List.of(redisKey), token);
        } catch (RuntimeException e) {
            log.warn("[管理面] 释放写锁失败，等待 TTL 过期：key={}，原因={}", redisKey, e.getMessage());
        }
    }
}
