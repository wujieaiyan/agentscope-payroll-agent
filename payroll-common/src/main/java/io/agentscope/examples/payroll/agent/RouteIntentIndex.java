package io.agentscope.examples.payroll.agent;

import java.util.List;

/**
 * 意图索引最小契约：生产实现走 ES，测试可用内存假实现验证自举、对拍与生命周期。
 */
interface RouteIntentIndex extends AutoCloseable {

    boolean ping();

    /** 不存在则创建；已存在时校验 mapping 维度，不一致抛 {@link IllegalStateException}。 */
    void ensureIndex();

    long count(String fingerprint, String model);

    void replace(
            String fingerprint,
            String model,
            List<RouteIntentSeeds.Sample> samples,
            List<float[]> vectors);

    /** 全量打分（回滚路径）：limit 为种子总数。 */
    List<SemanticRouteClassifier.Hit> top(
            String fingerprint, String model, float[] vector, int limit);

    /** 每标签 top1（默认路径）：单查询 collapse，返回 ≤ labels.size() 条。 */
    List<SemanticRouteClassifier.Hit> topPerLabel(
            String fingerprint, String model, float[] vector, List<String> labels);

    @Override
    void close();
}
