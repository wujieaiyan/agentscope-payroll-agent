package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import io.agentscope.examples.payroll.db.support.PayrollMappers;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.EmailStatus;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollEmailReport;
import io.agentscope.examples.payroll.domain.PayrollEmailResult;
import io.agentscope.examples.payroll.domain.PayrollRunItem;
import io.agentscope.examples.payroll.service.ApprovalService;
import io.agentscope.examples.payroll.service.DryRunEmailGateway;
import io.agentscope.examples.payroll.service.EmailGateway;
import io.agentscope.examples.payroll.service.ExcelExporter;
import io.agentscope.examples.payroll.service.PayrollRunService;
import io.agentscope.examples.payroll.service.PayrollServices;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class PayrollSendConcurrencyTest {

    private PayrollDatabase database;
    private PayrollServices services;
    private PayrollMappers mappers;
    private ApprovalService approvalService;
    private Path outputDir;

    @BeforeEach
    void setUp() throws IOException {
        database = MySqlTestDatabase.openDatabase("send-" + UUID.randomUUID());
        outputDir = Files.createTempDirectory("payroll-send-");
        services = PayrollServices.forDatabase(database, outputDir);
        mappers = PayrollMappers.forDatabase(database);
        approvalService = new ApprovalService(mappers.approvalStore(), mappers.payrollRunStore());
    }

    private PayrollRunService serviceWith(EmailGateway gateway) {
        return new PayrollRunService(
                services.engine(),
                services.repository(),
                mappers.payrollRunStore(),
                new ExcelExporter(),
                gateway,
                outputDir);
    }

    private long finalizedRun(PayrollRunService runService) {
        long runId = runService.preview("2026-10", "全部", Map.of()).run().runId();
        approvalService.submit(runId, AuthUser.system(), "月度核算");
        approvalService.approve(runId, AuthUser.system(), "同意");
        runService.finalizeRun(runId);
        return runId;
    }

    @Test
    @DisplayName("并发发送只允许一个请求认领成功，邮件网关只收到一轮")
    void onlyOneConcurrentSendWins() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        DryRunEmailGateway delegate = new DryRunEmailGateway();
        EmailGateway gateway =
                (period, items) -> {
                    calls.incrementAndGet();
                    entered.countDown();
                    try {
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return delegate.send(period, items);
                };
        PayrollRunService runService = serviceWith(gateway);
        long runId = finalizedRun(runService);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<PayrollEmailReport> winner =
                    pool.submit(() -> runService.sendAll(runId, true, "send-a"));
            assertTrue(entered.await(10, TimeUnit.SECONDS), "发送线程应已进入邮件网关");

            PayrollConflictException conflict =
                    assertThrows(
                            PayrollConflictException.class,
                            () -> runService.sendAll(runId, true, "send-b"));
            assertTrue(conflict.getMessage().contains("另一请求"), conflict.getMessage());

            release.countDown();
            PayrollEmailReport report = winner.get(15, TimeUnit.SECONDS);
            assertEquals(6, report.total());
            assertEquals(1, calls.get());
            assertEquals("SENT", runService.detail(runId).run().status());
        } finally {
            release.countDown();
            pool.shutdownNow();
            pool.awaitTermination(10, TimeUnit.SECONDS);
        }
    }

    @Test
    @DisplayName("重试跳过已成功明细，只发送剩余收件人")
    void retrySkipsAlreadyDelivered() {
        AtomicReference<List<String>> deliveredIds = new AtomicReference<>();
        DryRunEmailGateway delegate = new DryRunEmailGateway();
        EmailGateway gateway =
                (period, items) -> {
                    deliveredIds.set(items.stream().map(PayrollRunItem::employeeId).toList());
                    return delegate.send(period, items);
                };
        PayrollRunService runService = serviceWith(gateway);
        long runId = finalizedRun(runService);
        PayrollRunItem first = runService.detail(runId).items().get(0);
        mappers.payrollRunStore()
                .recordEmailResults(
                        runId,
                        List.of(
                                new PayrollEmailResult(
                                        first.employeeId(),
                                        first.employeeName(),
                                        first.email(),
                                        EmailStatus.SIMULATED_SUCCESS,
                                        "预置成功")));

        PayrollEmailReport report = runService.sendAll(runId, true, "retry-key");

        assertEquals(5, report.total());
        assertEquals(4, report.successCount());
        assertEquals(1, report.failureCount());
        List<String> ids = deliveredIds.get();
        assertNotNull(ids);
        assertEquals(5, ids.size());
        assertFalse(ids.contains(first.employeeId()), "已成功明细不应再次发送");
        assertEquals("SENT", runService.detail(runId).run().status());
    }

    @Test
    @DisplayName("另一令牌在发送进行中时冲突；同令牌 5 分钟内再次请求也判定进行中")
    void differentTokenDuringSendConflicts() {
        PayrollRunService runService = serviceWith(new DryRunEmailGateway());
        long runId = finalizedRun(runService);
        assertTrue(mappers.payrollRunStore().claimSend(runId, "token-a"));

        PayrollConflictException other =
                assertThrows(
                        PayrollConflictException.class,
                        () -> runService.sendAll(runId, true, "token-b"));
        assertTrue(other.getMessage().contains("另一请求"), other.getMessage());

        PayrollConflictException same =
                assertThrows(
                        PayrollConflictException.class,
                        () -> runService.sendAll(runId, true, "token-a"));
        assertTrue(same.getMessage().contains("发送进行中"), same.getMessage());
        assertEquals("FINALIZED", runService.detail(runId).run().status());
    }

    @Test
    @DisplayName("同令牌超过 5 分钟后允许续发并完成发送")
    void expiredClaimResumes() throws Exception {
        DryRunEmailGateway delegate = new DryRunEmailGateway();
        EmailGateway gateway = delegate;
        PayrollRunService runService = serviceWith(gateway);
        long runId = finalizedRun(runService);
        assertTrue(mappers.payrollRunStore().claimSend(runId, "token-resume"));
        try (Connection connection = database.dataSource().getConnection();
                PreparedStatement statement =
                        connection.prepareStatement(
                                "UPDATE payroll_runs SET send_started_at = ? WHERE run_id = ?")) {
            statement.setObject(1, LocalDateTime.now().minusMinutes(10));
            statement.setLong(2, runId);
            assertEquals(1, statement.executeUpdate());
        }

        PayrollEmailReport report = runService.sendAll(runId, true, "token-resume");

        assertEquals(6, report.total());
        assertEquals(5, report.successCount());
        assertEquals(1, report.failureCount());
        assertEquals("SENT", runService.detail(runId).run().status());
    }
}
