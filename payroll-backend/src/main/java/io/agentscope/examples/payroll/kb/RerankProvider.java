package io.agentscope.examples.payroll.kb;

import java.util.List;

/**
 * 重排接缝：输入查询与候选，输出与候选等长的分数（越大越相关）。
 *
 * <p>实现必须是纯函数且不抛异常：不可用、超时、响应异常在实现内转为
 * {@link Status#SKIPPED}/{@link Status#DEGRADED}，由 {@link KbRerankService} 决定降级。
 */
public interface RerankProvider {

    String name();

    Result rerank(String query, List<Candidate> candidates);

    /**
     * @param baseScore 融合分（0..1），启发式实现用于加权；外部模型可忽略
     */
    record Candidate(String chunkId, String titlePath, String content, double baseScore) {

        public Candidate {
            titlePath = titlePath == null ? "" : titlePath;
            content = content == null ? "" : content;
        }
    }

    enum Status {
        OK,
        SKIPPED,
        DEGRADED
    }

    /** 分数与候选按索引对齐；DEGRADED 时 scores 为空。 */
    record Result(double[] scores, Status status, String detail, long tookMs, int truncated) {

        public static Result ok(double[] scores, long tookMs, int truncated) {
            return new Result(scores, Status.OK, null, tookMs, truncated);
        }

        public static Result degraded(String detail, long tookMs, int truncated) {
            return new Result(new double[0], Status.DEGRADED, detail, tookMs, truncated);
        }

        public static Result skipped(String detail) {
            return new Result(new double[0], Status.SKIPPED, detail, 0, 0);
        }
    }
}