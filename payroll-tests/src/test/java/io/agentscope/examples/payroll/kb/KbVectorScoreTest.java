package io.agentscope.examples.payroll.kb;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** ES 与本地向量分必须使用同一余弦口径，避免同一条准入阈值在两条路径上含义不同。 */
class KbVectorScoreTest {

    @Test
    @DisplayName("原始余弦截断到 [0,1]：正交=0，同向=1")
    void normalizedVectorScoreClampsCosine() {
        assertEquals(0.0, KbElasticsearchService.normalizedVectorScore(-0.42), 1e-12);
        assertEquals(0.0, KbElasticsearchService.normalizedVectorScore(0.0), 1e-12);
        assertEquals(0.35, KbElasticsearchService.normalizedVectorScore(0.35), 1e-12);
        assertEquals(1.0, KbElasticsearchService.normalizedVectorScore(1.0), 1e-12);
        assertEquals(1.0, KbElasticsearchService.normalizedVectorScore(1.3), 1e-12);
    }

    @Test
    @DisplayName("ES 打分脚本保留原始余弦，不做 (1+cos)/2 缩放")
    void esScriptKeepsRawCosine() {
        assertTrue(KbElasticsearchService.VECTOR_SCORE_SCRIPT.contains("cosineSimilarity"));
        assertFalse(KbElasticsearchService.VECTOR_SCORE_SCRIPT.contains("+"));
    }
}
