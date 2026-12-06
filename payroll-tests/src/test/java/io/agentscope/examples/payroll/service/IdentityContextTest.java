package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.IdentitySnapshot;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class IdentityContextTest {

    private static final IdentitySnapshot WUJIE =
            IdentitySnapshot.of(
                    new AuthUser(2L, "wujie", "武杰", "EMPLOYEE", "员工", 3L, "研发部", Set.of()),
                    "EMP007",
                    "武杰",
                    "研发部",
                    2L);
    private static final IdentitySnapshot ADMIN =
            IdentitySnapshot.of(
                    new AuthUser(1L, "admin", "系统管理员", "ADMIN", "管理员", 1L, "信息部", Set.of()),
                    "",
                    "",
                    "",
                    0L);

    @AfterEach
    void clear() {
        IdentityContext.clear();
    }

    @Test
    @DisplayName("set 后当前线程可见，clear 后恢复为空")
    void setAndClear() {
        assertNull(IdentityContext.current());

        IdentityContext.set(WUJIE);
        assertSame(WUJIE, IdentityContext.current());

        IdentityContext.clear();
        assertNull(IdentityContext.current());
    }

    @Test
    @DisplayName("set(null) 等价于清理，避免残留上一轮身份")
    void setNullClears() {
        IdentityContext.set(WUJIE);
        IdentityContext.set(null);

        assertNull(IdentityContext.current());
    }

    @Test
    @DisplayName("并发线程各自持有独立快照，不串号")
    void isolatesAcrossThreads() throws Exception {
        IdentitySnapshot[] expected = {ADMIN, WUJIE};
        IdentitySnapshot[] observed = new IdentitySnapshot[2];
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(2);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < expected.length; i++) {
                int index = i;
                pool.submit(
                        () -> {
                            try {
                                IdentityContext.set(expected[index]);
                                ready.countDown();
                                assertTrue(start.await(5, TimeUnit.SECONDS));
                                observed[index] = IdentityContext.current();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                IdentityContext.clear();
                                done.countDown();
                            }
                        });
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS), "两个线程都应先完成设置");
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }

        assertSame(ADMIN, observed[0]);
        assertSame(WUJIE, observed[1]);
        assertNull(IdentityContext.current(), "主线程不应继承工作线程的快照");
    }

    @Test
    @DisplayName("工作线程清理后不污染主线程")
    void workerClearDoesNotAffectMainThread() throws Exception {
        IdentityContext.set(ADMIN);
        Thread worker = new Thread(() -> {
            IdentityContext.set(WUJIE);
            IdentityContext.clear();
        });
        worker.start();
        worker.join(5_000);

        assertEquals(ADMIN, IdentityContext.current());
    }
}
