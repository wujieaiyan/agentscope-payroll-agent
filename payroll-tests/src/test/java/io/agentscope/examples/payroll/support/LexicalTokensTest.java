package io.agentscope.examples.payroll.support;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class LexicalTokensTest {

    @Test
    @DisplayName("retrievalTokens 保持 CJK 单字、相邻二元组与拉丁词的原有顺序")
    void retrievalTokensKeepsCjkUnigramsAndBigrams() {
        assertEquals(List.of("年", "假", "年假", "5", "天"), LexicalTokens.retrievalTokens("年假5天"));
        assertEquals(List.of("kafka", "消", "息", "消息"), LexicalTokens.retrievalTokens("Kafka 消息"));
        assertEquals(List.of("年", "a", "假"), LexicalTokens.retrievalTokens("年A假"));
        assertEquals(List.of("a", "b"), LexicalTokens.retrievalTokens("A-B"));
        assertEquals(List.of(), LexicalTokens.retrievalTokens("   "));
        assertEquals(List.of(), LexicalTokens.retrievalTokens(null));
    }
}