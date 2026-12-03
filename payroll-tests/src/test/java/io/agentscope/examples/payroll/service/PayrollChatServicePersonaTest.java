package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.ChatContextSnapshot;
import io.agentscope.examples.payroll.domain.ChatMessage;
import io.agentscope.examples.payroll.domain.PayrollPolicy;
import io.agentscope.examples.payroll.memory.VectorMemoryService;
import io.agentscope.examples.payroll.repository.ChatContextStore;
import io.agentscope.examples.payroll.repository.JsonPayrollRepository;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PayrollChatServicePersonaTest {

    private final PayrollEngine engine =
            new PayrollEngine(JsonPayrollRepository.demo(), PayrollPolicy.demoPolicy());

    @Test
    @DisplayName("首次绑定角色不清空上下文，切换角色时清空并重写角色键")
    void switchingPersonaResetsConversationContext() {
        PersonaStore store = new PersonaStore();
        PayrollChatService service =
                new PayrollChatService(engine, store, 11, 7, false, VectorMemoryService.disabled());

        service.applyPersona("flow:emotion", ChatStreamListener.NOOP);
        assertEquals("flow:emotion", store.persona);
        assertTrue(store.saved.isEmpty(), "首次绑定角色不应清空刚加载的上下文");

        service.applyPersona("flow:payroll", ChatStreamListener.NOOP);
        assertEquals("flow:payroll", store.persona);
        assertEquals(1, store.saved.size());
        assertEquals(ChatContextSnapshot.EMPTY, store.saved.get(0));

        service.applyPersona("flow:payroll", ChatStreamListener.NOOP);
        assertEquals(1, store.saved.size(), "角色未变化时不应重复清空上下文");
    }

    @Test
    @DisplayName("没有会话 id 的 CLI 场景不读写角色绑定")
    void personaIsSkippedWithoutSessionId() {
        PersonaStore store = new PersonaStore();
        PayrollChatService service =
                new PayrollChatService(engine, store, 0, 0, false, VectorMemoryService.disabled());

        service.applyPersona("flow:emotion", ChatStreamListener.NOOP);

        assertEquals("", store.persona);
        assertTrue(store.saved.isEmpty());
    }

    @Test
    @DisplayName("定义漂移 notice：保留上下文并提示，签名更新入档")
    void definitionDriftNoticeKeepsContext() {
        PersonaStore store = new PersonaStore();
        PayrollChatService service = serviceWithDriftMode(store, "notice");

        service.applyPersona("agent:calc", "sig-A", ChatStreamListener.NOOP);
        assertEquals("sig-A", store.sig, "首次绑定应记录签名");

        PayrollChatService.PersonaOutcome outcome =
                service.applyPersona("agent:calc", "sig-B", ChatStreamListener.NOOP);

        assertTrue(outcome.note().contains("已更新"), "应提示定义已更新");
        assertTrue(store.saved.isEmpty(), "notice 模式不清空会话上下文");
        assertEquals("sig-B", store.sig, "漂移后应更新签名");
    }

    @Test
    @DisplayName("定义漂移 reset：清空会话上下文与未确认提案")
    void definitionDriftResetClearsContext() {
        PersonaStore store = new PersonaStore();
        PayrollChatService service = serviceWithDriftMode(store, "reset");

        service.applyPersona("agent:calc", "sig-A", ChatStreamListener.NOOP);
        PayrollChatService.PersonaOutcome outcome =
                service.applyPersona("agent:calc", "sig-B", ChatStreamListener.NOOP);

        assertTrue(outcome.note().contains("已重置"), "应提示上下文已重置");
        assertEquals(1, store.saved.size(), "reset 模式应清空一次上下文");
        assertEquals(ChatContextSnapshot.EMPTY, store.saved.get(0));
        assertEquals("sig-B", store.sig);
    }

    @Test
    @DisplayName("定义漂移 off：不检测、不提示、不改写签名")
    void definitionDriftOffIgnoresChange() {
        PersonaStore store = new PersonaStore();
        PayrollChatService service = serviceWithDriftMode(store, "off");

        service.applyPersona("agent:calc", "sig-A", ChatStreamListener.NOOP);
        PayrollChatService.PersonaOutcome outcome =
                service.applyPersona("agent:calc", "sig-B", ChatStreamListener.NOOP);

        assertEquals("", outcome.note(), "off 模式不应提示");
        assertTrue(store.saved.isEmpty(), "off 模式不清空上下文");
        assertEquals("sig-A", store.sig, "off 模式不改写签名");
    }

    @Test
    @DisplayName("签名未变化时不触发漂移也不重复写库")
    void unchangedSignatureDoesNotRewrite() {
        PersonaStore store = new PersonaStore();
        PayrollChatService service = serviceWithDriftMode(store, "notice");

        service.applyPersona("agent:calc", "sig-A", ChatStreamListener.NOOP);
        assertEquals(1, store.sigWrites);

        PayrollChatService.PersonaOutcome outcome =
                service.applyPersona("agent:calc", "sig-A", ChatStreamListener.NOOP);

        assertEquals("", outcome.note());
        assertEquals(1, store.sigWrites, "签名未变化时不应重复写入");
    }

    /** 用完整构造器注入漂移策略；applyPersona 仅依赖 store/sessionId/userId/memory，其余传默认值。 */
    private PayrollChatService serviceWithDriftMode(PersonaStore store, String mode) {
        return new PayrollChatService(
                engine,
                store,
                11L,
                7L,
                false,
                VectorMemoryService.disabled(),
                () -> null,
                () -> null,
                () -> null,
                () -> List.of(),
                null,
                false,
                () -> false,
                15,
                null,
                null,
                null,
                Set.of(),
                null,
                null,
                null,
                null,
                null,
                40,
                null,
                mode);
    }

    private static final class PersonaStore implements ChatContextStore {

        private String persona = "";
        private String sig = "";
        private int sigWrites;
        private final List<ChatContextSnapshot> saved = new ArrayList<>();

        @Override
        public ChatContextSnapshot loadContext(long sessionId) {
            return ChatContextSnapshot.EMPTY;
        }

        @Override
        public void saveContext(long sessionId, ChatContextSnapshot snapshot) {
            saved.add(snapshot);
        }

        @Override
        public List<ChatMessage> messages(long sessionId) {
            return List.of();
        }

        @Override
        public String persona(long sessionId) {
            return persona;
        }

        @Override
        public void savePersona(long sessionId, String persona) {
            this.persona = persona;
        }

        @Override
        public String agentDefinitionSig(long sessionId) {
            return sig;
        }

        @Override
        public void saveAgentDefinitionSig(long sessionId, String signature) {
            this.sig = signature == null ? "" : signature;
            sigWrites++;
        }
    }
}
