package io.agentscope.examples.payroll.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CacheScopeIdentityTest {

    private static final Set<String> PERMISSIONS = Set.of("payroll:read", "kb:read");

    @AfterEach
    void clearScope() {
        SemanticCacheContext.clear();
    }

    @Test
    @DisplayName("同部门同权限不同 userId 的缓存键不同")
    void differentUsersNeverShareCacheKey() {
        SemanticCacheContext.set(SemanticCacheContext.fingerprint(11L, PERMISSIONS));

        String first = PayrollChatService.answerCacheScope("agent:calc", "deepseek:chat", 1L, "");
        String second = PayrollChatService.answerCacheScope("agent:calc", "deepseek:chat", 2L, "");

        assertNotEquals(first, second);

        String fingerprint = SemanticCacheContext.scope();
        assertTrue(first.contains(fingerprint), "缓存键应保留部门/权限指纹：" + first);
        assertTrue(second.contains(fingerprint), "缓存键应保留部门/权限指纹：" + second);
        assertTrue(first.endsWith("|u=1"), "缓存键应追加提问者 ID：" + first);
        assertTrue(second.endsWith("|u=2"), "缓存键应追加提问者 ID：" + second);
    }

    @Test
    @DisplayName("同一用户同一指纹生成稳定缓存键")
    void sameUserSameFingerprintIsStable() {
        SemanticCacheContext.set(SemanticCacheContext.fingerprint(11L, PERMISSIONS));

        String first = PayrollChatService.answerCacheScope("agent:calc", "deepseek:chat", 7L, "");
        String again = PayrollChatService.answerCacheScope("agent:calc", "deepseek:chat", 7L, "");

        assertEquals(first, again);
    }

    @Test
    @DisplayName("部门或权限变化时缓存键随之拆分")
    void fingerprintChangeSplitsCacheKey() {
        SemanticCacheContext.set(SemanticCacheContext.fingerprint(11L, PERMISSIONS));
        String baseline = PayrollChatService.answerCacheScope("agent:calc", "m", 7L, "");

        SemanticCacheContext.set(SemanticCacheContext.fingerprint(12L, PERMISSIONS));
        String otherDepartment = PayrollChatService.answerCacheScope("agent:calc", "m", 7L, "");

        SemanticCacheContext.set(SemanticCacheContext.fingerprint(11L, Set.of("payroll:read")));
        String otherPermissions = PayrollChatService.answerCacheScope("agent:calc", "m", 7L, "");

        assertNotEquals(baseline, otherDepartment);
        assertNotEquals(baseline, otherPermissions);
    }

    @Test
    @DisplayName("画像后缀追加在用户维度之后，个性化答复单独成键")
    void profileSuffixAppendsAfterUserDimension() {
        SemanticCacheContext.set(SemanticCacheContext.fingerprint(11L, PERMISSIONS));

        String plain = PayrollChatService.answerCacheScope("agent:calc", "m", 7L, "");
        String personalized =
                PayrollChatService.answerCacheScope("agent:calc", "m", 7L, "|profile=v2");

        assertNotEquals(plain, personalized);
        assertTrue(personalized.endsWith("|u=7|profile=v2"), "画像维度应排在用户维度之后：" + personalized);
    }
}
