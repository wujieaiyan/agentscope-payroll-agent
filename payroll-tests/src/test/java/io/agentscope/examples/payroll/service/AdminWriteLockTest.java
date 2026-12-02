package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.agentscope.examples.payroll.config.DeploymentMode;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class AdminWriteLockTest {

    private StringRedisTemplate redis;
    private ValueOperations<String, String> values;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redis = mock(StringRedisTemplate.class);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
    }

    @Test
    @DisplayName("无 Redis 时直接执行，不尝试加锁")
    void withoutRedisRunsDirectly() {
        AdminWriteLock lock = new AdminWriteLock(null, DeploymentMode.SINGLE, 30, 0L);
        AtomicInteger runs = new AtomicInteger();

        lock.run("orders", runs::incrementAndGet);

        assertEquals(1, runs.get());
    }

    @Test
    @DisplayName("cluster 模式缺少 Redis 时拒绝启动")
    void clusterRequiresRedis() {
        assertThrows(
                IllegalStateException.class,
                () -> new AdminWriteLock(null, DeploymentMode.CLUSTER, 30, 0L));
    }

    @Test
    @DisplayName("拿到锁后执行动作并按 dataId 前缀加锁")
    void acquiresAndRuns() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        AdminWriteLock lock = new AdminWriteLock(redis, DeploymentMode.SINGLE, 30, 0L);
        AtomicInteger runs = new AtomicInteger();

        lock.run("orders", runs::incrementAndGet);

        assertEquals(1, runs.get());
        verify(values, times(1))
                .setIfAbsent(eq("payroll:admin:lock:orders"), anyString(), eq(Duration.ofSeconds(30)));
    }

    @Test
    @DisplayName("同线程重入同一目标只加锁一次")
    void reentrantOnSameTarget() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        AdminWriteLock lock = new AdminWriteLock(redis, DeploymentMode.SINGLE, 30, 0L);
        AtomicInteger runs = new AtomicInteger();

        lock.run(
                "orders",
                () -> {
                    lock.run("orders", runs::incrementAndGet);
                    runs.incrementAndGet();
                });

        assertEquals(2, runs.get());
        verify(values, times(1)).setIfAbsent(anyString(), anyString(), any(Duration.class));
    }

    @Test
    @DisplayName("等待超时抛 409 冲突，且不执行动作")
    void timesOutAsConflict() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);
        AdminWriteLock lock = new AdminWriteLock(redis, DeploymentMode.SINGLE, 30, 0L);
        AtomicInteger runs = new AtomicInteger();

        assertThrows(PayrollConflictException.class, () -> lock.run("orders", runs::incrementAndGet));
        assertEquals(0, runs.get());
    }

    @Test
    @DisplayName("single 模式 Redis 异常回退执行，动作不被阻断")
    void singleFallsBackOnRedisFailure() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        AdminWriteLock lock = new AdminWriteLock(redis, DeploymentMode.SINGLE, 30, 0L);
        AtomicInteger runs = new AtomicInteger();

        lock.run("orders", runs::incrementAndGet);

        assertEquals(1, runs.get());
    }

    @Test
    @DisplayName("cluster 模式 Redis 异常按 503 快速失败")
    void clusterFailsFastOnRedisFailure() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenThrow(new RuntimeException("redis down"));
        AdminWriteLock lock = new AdminWriteLock(redis, DeploymentMode.CLUSTER, 30, 0L);
        AtomicInteger runs = new AtomicInteger();

        assertThrows(
                PayrollUnavailableException.class, () -> lock.run("orders", runs::incrementAndGet));
        assertEquals(0, runs.get());
    }
}
