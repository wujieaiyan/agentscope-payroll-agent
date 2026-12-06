package io.agentscope.examples.payroll.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.agentscope.examples.payroll.chat.ChatAttachmentService;
import io.agentscope.examples.payroll.domain.AuthUser;
import io.agentscope.examples.payroll.domain.ChatMessage;
import io.agentscope.examples.payroll.domain.PayrollUnavailableException;
import io.agentscope.examples.payroll.kb.KbPermissionService;
import io.agentscope.examples.payroll.kb.KbSeriesStore;
import io.agentscope.examples.payroll.service.AgentRuntimeClient;
import io.agentscope.examples.payroll.service.AuditService;
import io.agentscope.examples.payroll.service.AuthService;
import io.agentscope.examples.payroll.service.ChatFeedbackService;
import io.agentscope.examples.payroll.service.ChatQuotaService;
import io.agentscope.examples.payroll.service.ChatSessionManager;
import io.agentscope.examples.payroll.service.ChatSseSubscription;
import io.agentscope.examples.payroll.service.SseCallbacks;
import io.agentscope.examples.payroll.service.TeamRunQueryService;
import io.agentscope.examples.payroll.service.TokenBudgetService;
import io.agentscope.examples.payroll.usage.LlmUsageStore;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

class ChatSessionControllerTest {

    private static final long USER_ID = 7L;
    private static final long SESSION_ID = 11L;

    private final ChatSessionManager manager = mock(ChatSessionManager.class);
    private final ChatFeedbackService feedbackService = mock(ChatFeedbackService.class);
    private final TeamRunQueryService teamQueryService = mock(TeamRunQueryService.class);
    private final AuditService auditService = mock(AuditService.class);
    private final AuthService authService = mock(AuthService.class);
    private final ChatQuotaService chatQuotaService = mock(ChatQuotaService.class);
    private final TokenBudgetService tokenBudgetService =
            new TokenBudgetService(mock(LlmUsageStore.class), 0);
    private final AgentRuntimeClient runtimeClient = mock(AgentRuntimeClient.class);
    private final KbPermissionService kbPermissionService = mock(KbPermissionService.class);
    private final KbSeriesStore kbSeriesStore = mock(KbSeriesStore.class);
    private final ChatAttachmentService attachmentService = mock(ChatAttachmentService.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);

    @BeforeEach
    void setUp() {
        when(authService.currentUser(request))
                .thenReturn(
                        new AuthUser(
                                USER_ID,
                                "zhangwei",
                                "张伟",
                                "EMPLOYEE",
                                "员工",
                                3L,
                                "研发部",
                                Set.of()));
    }

    @Test
    @DisplayName("执行器饱和时释放配额并映射为 429")
    void executorRejectionReleasesQuota() {
        ChatSessionController controller = controller(task -> {
            throw new RejectedExecutionException("full");
        });
        when(chatQuotaService.tryAcquire(USER_ID)).thenReturn(true);
        double connectionsBefore = sseConnections();

        TooManyRequestsException error =
                assertThrows(
                        TooManyRequestsException.class,
                        () ->
                                controller.stream(
                                        SESSION_ID, message("帮我查一下上个月工资"), null, request));

        assertTrue(error.getMessage().contains("请求过多"));
        verify(chatQuotaService).release(USER_ID);
        assertEquals(connectionsBefore, sseConnections(), "拒绝路径不得残留 SSE 连接计数");
    }

    @Test
    @DisplayName("对话配额已满时直接拒绝，不进入执行器")
    void quotaExhaustedRejectsWithoutScheduling() {
        Executor unused = mock(Executor.class);
        ChatSessionController controller = controller(unused);
        when(chatQuotaService.tryAcquire(USER_ID)).thenReturn(false);
        double connectionsBefore = sseConnections();

        assertThrows(
                TooManyRequestsException.class,
                () -> controller.stream(SESSION_ID, message("你好"), null, request));

        verifyNoInteractions(unused);
        verify(chatQuotaService, never()).release(anyLong());
        assertEquals(connectionsBefore, sseConnections(), "配额拒绝路径不得残留 SSE 连接计数");
    }

    @Test
    @DisplayName("执行器抛出非拒绝异常时同样释放配额并原样抛出")
    void unexpectedExecutorFailureReleasesQuota() {
        IllegalStateException boom = new IllegalStateException("执行器异常");
        ChatSessionController controller = controller(task -> {
            throw boom;
        });
        when(chatQuotaService.tryAcquire(USER_ID)).thenReturn(true);

        IllegalStateException error =
                assertThrows(
                        IllegalStateException.class,
                        () -> controller.stream(SESSION_ID, message("你好"), null, request));

        assertSame(boom, error);
        verify(chatQuotaService).release(USER_ID);
    }

    @Test
    @DisplayName("运行期不可用时标记轮次失败并返回已完成的 SSE")
    void runtimeUnavailableMarksTurnFailed() {
        ChatSessionController controller = controller(Runnable::run);
        ChatSessionManager.TurnContext turn = turnContext();
        when(chatQuotaService.tryAcquire(USER_ID)).thenReturn(true);
        when(attachmentService.prepare(USER_ID, SESSION_ID, List.of()))
                .thenReturn(new ChatAttachmentService.PreparedAttachments(List.of(), ""));
        when(manager.beginIdempotentTurn(USER_ID, SESSION_ID, "帮我查一下上个月工资", null))
                .thenReturn(turnStart(turn));
        when(manager.turnEvents(USER_ID, SESSION_ID, turn.turnId(), 0L, 1)).thenReturn(List.of());
        when(runtimeClient.enabled()).thenReturn(true);
        doThrow(new PayrollUnavailableException("运行时不可用"))
                .when(runtimeClient)
                .submit(eq(turn), eq("帮我查一下上个月工资"), eq(""), any());

        SseEmitter emitter =
                controller.stream(SESSION_ID, message("帮我查一下上个月工资"), null, request);

        assertNotNull(emitter);
        verify(manager).failTurn(turn, "运行时不可用");
    }

    @Test
    @DisplayName("空问题在占用配额前返回 SSE 错误")
    void blankMessageDoesNotAcquireQuota() {
        ChatSessionController controller = controller(Runnable::run);

        SseEmitter emitter = controller.stream(SESSION_ID, message("  "), null, request);

        assertNotNull(emitter);
        verifyNoInteractions(chatQuotaService);
    }

    @Test
    @DisplayName("推送模式下终态回调释放一次配额并关闭订阅")
    void pushModeReleasesQuotaOnTerminal() {
        ChatSessionManager.TurnContext turn = turnContext();
        when(chatQuotaService.tryAcquire(USER_ID)).thenReturn(true);
        when(attachmentService.prepare(USER_ID, SESSION_ID, List.of()))
                .thenReturn(new ChatAttachmentService.PreparedAttachments(List.of(), ""));
        when(manager.beginIdempotentTurn(USER_ID, SESSION_ID, "查一下工资", null))
                .thenReturn(turnStart(turn));
        when(manager.turn(USER_ID, SESSION_ID, turn.turnId())).thenReturn(null);
        when(runtimeClient.enabled()).thenReturn(true);
        ChatSseSubscription subscription = mock(ChatSseSubscription.class);
        ArgumentCaptor<SseCallbacks> captured = ArgumentCaptor.forClass(SseCallbacks.class);
        when(manager.subscribe(
                        eq(USER_ID),
                        eq(SESSION_ID),
                        eq(turn.turnId()),
                        eq(0L),
                        anyLong(),
                        captured.capture()))
                .thenReturn(subscription);

        ChatSessionController controller = controller(Runnable::run, "push");
        controller.stream(SESSION_ID, message("查一下工资"), null, request);

        verify(chatQuotaService, never()).release(USER_ID);
        captured.getValue().onTerminal().run();
        verify(chatQuotaService, times(1)).release(USER_ID);
        verify(subscription).close();
    }

    @Test
    @DisplayName("推送订阅注册失败时返回错误并释放配额")
    void pushSubscriptionFailureReleasesQuota() {
        ChatSessionManager.TurnContext turn = turnContext();
        when(chatQuotaService.tryAcquire(USER_ID)).thenReturn(true);
        when(attachmentService.prepare(USER_ID, SESSION_ID, List.of()))
                .thenReturn(new ChatAttachmentService.PreparedAttachments(List.of(), ""));
        when(manager.beginIdempotentTurn(USER_ID, SESSION_ID, "查一下工资", null))
                .thenReturn(turnStart(turn));
        when(manager.turn(USER_ID, SESSION_ID, turn.turnId())).thenReturn(null);
        when(runtimeClient.enabled()).thenReturn(true);
        when(manager.subscribe(
                        eq(USER_ID),
                        eq(SESSION_ID),
                        eq(turn.turnId()),
                        eq(0L),
                        anyLong(),
                        any(SseCallbacks.class)))
                .thenThrow(new IllegalStateException("订阅失败"));

        ChatSessionController controller = controller(Runnable::run, "push");
        controller.stream(SESSION_ID, message("查一下工资"), null, request);

        verify(chatQuotaService, times(1)).release(USER_ID);
    }

    @Test
    @DisplayName("幂等命中续流时不重复提交运行期、不重复绑定附件、不标记失败")
    void resumedTurnSkipsResubmitAndBind() {
        ChatSessionManager.TurnContext turn = turnContext();
        when(chatQuotaService.tryAcquire(USER_ID)).thenReturn(true);
        when(attachmentService.prepare(USER_ID, SESSION_ID, List.of()))
                .thenReturn(new ChatAttachmentService.PreparedAttachments(List.of(), ""));
        when(manager.beginIdempotentTurn(USER_ID, SESSION_ID, "查一下工资", "key-1"))
                .thenReturn(new ChatSessionManager.TurnStart(turn, true));
        when(manager.turn(USER_ID, SESSION_ID, turn.turnId())).thenReturn(null);
        when(manager.subscribe(
                        eq(USER_ID),
                        eq(SESSION_ID),
                        eq(turn.turnId()),
                        eq(0L),
                        anyLong(),
                        any(SseCallbacks.class)))
                .thenReturn(mock(ChatSseSubscription.class));

        ChatSessionController controller = controller(Runnable::run, "push");
        controller.stream(SESSION_ID, message("查一下工资"), "key-1", request);

        verify(runtimeClient, never()).submit(any(), any(), any());
        verify(attachmentService, never()).bind(anyLong(), anyLong(), any(), anyLong());
        verify(manager, never()).failTurn(any(), any());
    }

    @Test
    @DisplayName("不带游标的历史消息保留裸数组旧契约")
    void messagesWithoutCursorKeepLegacyArray() {
        List<ChatMessage> all =
                List.of(chatMessage(1L, "USER", "问题"), chatMessage(2L, "ASSISTANT", "回答"));
        when(manager.messages(USER_ID, SESSION_ID)).thenReturn(all);

        ApiResponse response = controller(Runnable::run).messages(SESSION_ID, null, null, request);

        assertSame(all, response.data());
        verify(manager, never()).messagesBefore(anyLong(), anyLong(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("带游标的历史消息返回最新一页 {items, has_more}")
    void messagesWithCursorReturnNewestPage() {
        List<ChatMessage> fetched =
                List.of(
                        chatMessage(8L, "USER", "问题4"),
                        chatMessage(9L, "ASSISTANT", "回答4"),
                        chatMessage(10L, "USER", "问题5"));
        when(manager.messagesBefore(USER_ID, SESSION_ID, 11L, 3)).thenReturn(fetched);

        ApiResponse response = controller(Runnable::run).messages(SESSION_ID, 11L, 2, request);

        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.data();
        assertEquals(true, body.get("has_more"));
        @SuppressWarnings("unchecked")
        List<ChatMessage> items = (List<ChatMessage>) body.get("items");
        assertEquals(List.of(9L, 10L), items.stream().map(ChatMessage::id).toList());
    }

    private ChatSessionController controller(Executor executor) {
        return controller(executor, "legacy");
    }

    private ChatSessionController controller(Executor executor, String sseMode) {
        return new ChatSessionController(
                manager,
                feedbackService,
                teamQueryService,
                auditService,
                authService,
                chatQuotaService,
                tokenBudgetService,
                runtimeClient,
                kbPermissionService,
                kbSeriesStore,
                attachmentService,
                org.mockito.Mockito.mock(
                        io.agentscope.examples.payroll.db.EmployeeBindingStore.class),
                3,
                sseMode,
                executor,
                executor);
    }

    private static ChatMessage chatMessage(long id, String role, String content) {
        return new ChatMessage(id, SESSION_ID, role, content, List.of(), "test", LocalDateTime.now());
    }

    private static ChatSessionController.ChatMessageRequest message(String text) {
        return new ChatSessionController.ChatMessageRequest(text, null);
    }

    private static ChatSessionManager.TurnContext turnContext() {
        return new ChatSessionManager.TurnContext(
                "turn-1", USER_ID, SESSION_ID, 21L, 1L, "token", "node-a", null);
    }

    private static ChatSessionManager.TurnStart turnStart(ChatSessionManager.TurnContext turn) {
        return new ChatSessionManager.TurnStart(turn, false);
    }

    private static double sseConnections() {
        io.micrometer.core.instrument.Gauge gauge =
                io.micrometer.core.instrument.Metrics.globalRegistry
                        .find(io.agentscope.examples.payroll.service.TurnMetrics.SSE_CONNECTIONS)
                        .gauge();
        return gauge == null ? 0 : gauge.value();
    }
}
