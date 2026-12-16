package io.agentscope.examples.payroll.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SkillExecutionSettingsTest {

    @Test
    @DisplayName("空白开关视为关闭，显式 false 关闭，其余开启")
    void parsesEnabledFlag() {
        assertFalse(SkillExecutionSettings.fromValues(null, "u", "t", 1000).enabled());
        assertFalse(SkillExecutionSettings.fromValues("", "u", "t", 1000).enabled());
        assertFalse(SkillExecutionSettings.fromValues(" false ", "u", "t", 1000).enabled());
        assertTrue(SkillExecutionSettings.fromValues("true", "u", "t", 1000).enabled());
        assertTrue(SkillExecutionSettings.fromValues("1", "u", "t", 1000).enabled());
    }

    @Test
    @DisplayName("三者齐备才 configured，超时上限收敛到 10 秒")
    void requiresAllValues() {
        assertTrue(SkillExecutionSettings.fromValues("true", "http://127.0.0.1:8200", "t", 5000).configured());
        assertFalse(SkillExecutionSettings.fromValues("true", "", "t", 5000).configured());
        assertFalse(SkillExecutionSettings.fromValues("true", "http://127.0.0.1:8200", " ", 5000).configured());
        assertFalse(SkillExecutionSettings.fromValues("false", "http://127.0.0.1:8200", "t", 5000).configured());
        assertEquals(
                SkillExecutionSettings.MAX_TIMEOUT_MS,
                SkillExecutionSettings.fromValues("true", "u", "t", 99_999).timeoutMs());
        assertEquals(
                SkillExecutionSettings.DEFAULT_TIMEOUT_MS,
                SkillExecutionSettings.fromValues("true", "u", "t", 0).timeoutMs());
    }
}
