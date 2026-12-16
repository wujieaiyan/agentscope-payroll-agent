package io.agentscope.examples.payroll.db.support;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * 通过 {@code junit-platform.properties} 自动发现：每条用例结束后关池并删除该用例打开的
 * {@code payroll_t_*} schema，避免测试代码逐处写 {@code close()} 时漏删。
 */
public final class MySqlTestDatabaseCleanupExtension implements AfterEachCallback {

    @Override
    public void afterEach(ExtensionContext context) {
        MySqlTestDatabase.cleanupCurrentThread();
    }
}
