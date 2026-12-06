package io.agentscope.examples.payroll.service;

import io.agentscope.examples.payroll.domain.IdentitySnapshot;

/**
 * 轮次执行线程内的身份快照，生命周期与 {@link SemanticCacheContext} 一致：
 * runtime 收到提交后 set，执行结束 clear。非 Web 调用（CLI/评测）没有快照时返回 null。
 */
public final class IdentityContext {

    private static final ThreadLocal<IdentitySnapshot> CURRENT = new ThreadLocal<>();

    private IdentityContext() {}

    public static void set(IdentitySnapshot snapshot) {
        if (snapshot == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(snapshot);
        }
    }

    public static IdentitySnapshot current() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
