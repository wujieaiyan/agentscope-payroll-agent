package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 规格 §4.2/§4.3：词条规范化、哈希、二元组与 Dice 系数。 */
class KbFaqMatcherTest {

    @Test
    @DisplayName("规范化：NFKC、小写、合并空白、去首尾标点")
    void normalizesText() {
        assertEquals("年假如何申请", KbFaqMatcher.normalize("  年假如何申请？？！ "));
        assertEquals("abc 123", KbFaqMatcher.normalize("ＡＢＣ　１２３"));
        assertEquals("年假 怎么 申请", KbFaqMatcher.normalize("  “年假   怎么\t申请”  "));
        assertEquals("", KbFaqMatcher.normalize("  ！！！  "));
        assertEquals("", KbFaqMatcher.normalize(null));
    }

    @Test
    @DisplayName("SHA-256 为小写十六进制且对规范化文本确定")
    void hashesNormalizedText() {
        assertEquals(
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
                KbFaqMatcher.sha256Hex("abc"));
        assertEquals(
                KbFaqMatcher.sha256Hex(KbFaqMatcher.normalize("年假？")),
                KbFaqMatcher.sha256Hex(KbFaqMatcher.normalize("年假")));
    }

    @Test
    @DisplayName("二元组按码点切分，Dice 系数在 0 到 1 之间")
    void bigramsAndDice() {
        Set<String> first = KbFaqMatcher.bigrams("年假申请");
        assertEquals(Set.of("年假", "假申", "申请"), first);
        assertEquals(1, KbFaqMatcher.bigrams("a").size());
        assertTrue(KbFaqMatcher.bigrams("").isEmpty());

        assertEquals(1.0, KbFaqMatcher.dice(first, first), 0.0001);
        assertEquals(0.0, KbFaqMatcher.dice(first, Set.of("病假")), 0.0001);
        assertEquals(0.0, KbFaqMatcher.dice(first, Set.of()), 0.0001);
        // 年假申请 vs 年假申请流程：共同 3 个，3+5=8 → 6/8=0.75
        assertEquals(
                0.75,
                KbFaqMatcher.dice(first, KbFaqMatcher.bigrams("年假申请流程")),
                0.0001);
    }
}
