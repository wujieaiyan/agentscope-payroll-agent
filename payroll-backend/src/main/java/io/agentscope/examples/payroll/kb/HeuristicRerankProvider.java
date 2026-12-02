package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.support.LexicalTokens;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 启发式重排：0.7 融合分 + 0.3 查询词覆盖 + 0.05 标题包含。
 *
 * <p>与历史实现逐字一致，默认路径不改变现有检索排序。
 */
final class HeuristicRerankProvider implements RerankProvider {

    static final String NAME = "heuristic";
    static final String MODEL_ID = "local-hash-rerank";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public Result rerank(String query, List<Candidate> candidates) {
        long started = System.currentTimeMillis();
        String safeQuery = query == null ? "" : query;
        Set<String> queryTokens = new HashSet<>(LexicalTokens.retrievalTokens(safeQuery));
        String queryLower = safeQuery.toLowerCase(Locale.ROOT);
        double[] scores = new double[candidates.size()];
        for (int i = 0; i < candidates.size(); i++) {
            Candidate candidate = candidates.get(i);
            Set<String> tokens = new HashSet<>(LexicalTokens.retrievalTokens(candidate.content()));
            long matched = tokens.stream().filter(queryTokens::contains).count();
            double coverage =
                    queryTokens.isEmpty() ? 0 : (double) matched / queryTokens.size();
            double titleBonus =
                    !candidate.titlePath().isBlank()
                                    && candidate.titlePath()
                                            .toLowerCase(Locale.ROOT)
                                            .contains(queryLower)
                            ? 0.05
                            : 0;
            scores[i] = Math.min(1, 0.7 * candidate.baseScore() + 0.3 * coverage + titleBonus);
        }
        return Result.ok(scores, System.currentTimeMillis() - started, 0);
    }
}