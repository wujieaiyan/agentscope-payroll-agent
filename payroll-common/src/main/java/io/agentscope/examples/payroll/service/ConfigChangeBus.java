package io.agentscope.examples.payroll.service;

/**
 * 跨节点配置变更广播：某个节点成功写入 Nacos 配置后，通知其它节点立即清掉本地快照。
 *
 * <p>语义是「尽力而为、至多一次」：消息可以丢，订阅方只负责失效，正确性最终由各注册表自身的
 * TTL 兜底。没有 Redis（单机/测试）时使用 {@link #noop()}，行为与改造前一致。
 */
public interface ConfigChangeBus extends AutoCloseable {

    /** 广播一次变更；实现不得抛出异常，失败只记日志并由 TTL 兜底。 */
    void publish(String target);

    /** 订阅某个目标的变更；回调运行在订阅线程，需自行保证线程安全。 */
    void subscribe(String target, Runnable listener);

    @Override
    default void close() {
        // no-op
    }

    static ConfigChangeBus noop() {
        return NoopConfigChangeBus.INSTANCE;
    }
}

/** 无 Redis 时的空实现：发布与订阅都是空操作，单机部署不引入额外线程与连接。 */
final class NoopConfigChangeBus implements ConfigChangeBus {

    static final NoopConfigChangeBus INSTANCE = new NoopConfigChangeBus();

    private NoopConfigChangeBus() {
    }

    @Override
    public void publish(String target) {
        // no-op
    }

    @Override
    public void subscribe(String target, Runnable listener) {
        // no-op
    }
}
