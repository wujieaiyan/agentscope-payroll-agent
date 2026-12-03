package io.agentscope.examples.payroll.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.domain.Citation;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class CitationGuardTest {

    @Test
    @DisplayName("正文引用都有对应来源时不报越界")
    void referencedIndicesAreValid() {
        assertTrue(CitationGuard.invalid("年假五天[1]，婚假三天[2]。", citations(1, 2)).isEmpty());
        assertTrue(CitationGuard.invalid("没有角标的回答。", citations(1, 2)).isEmpty());
        assertTrue(CitationGuard.invalid(null, citations(1)).isEmpty());
    }

    @Test
    @DisplayName("越界与缺失来源的引用按首次出现顺序去重返回")
    void outOfRangeIndicesAreReported() {
        assertEquals(
                List.of(9, 3, 0),
                CitationGuard.invalid("按制度[9]，另有说明[3]，再次引用[9]和[0]。", citations(1, 2)));
    }

    @Test
    @DisplayName("本轮没有任何引用时，正文角标全部视为越界")
    void citationsAbsentMeansAllMarksInvalid() {
        assertEquals(List.of(1, 2), CitationGuard.invalid("依据[1]与[2]。", List.of()));
    }

    private static List<Citation> citations(int... indices) {
        return java.util.Arrays.stream(indices)
                .mapToObj(
                        index ->
                                new Citation(
                                        index,
                                        "K" + index,
                                        1L,
                                        "制度库",
                                        10L + index,
                                        "员工手册",
                                        100L + index,
                                        3,
                                        "休假",
                                        0.9,
                                        List.of("bm25"),
                                        "年假" + index + "天"))
                .toList();
    }
}
