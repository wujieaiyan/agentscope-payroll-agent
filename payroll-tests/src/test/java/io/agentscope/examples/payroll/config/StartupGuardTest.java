package io.agentscope.examples.payroll.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class StartupGuardTest {

    @Test
    void rejectsNonMysqlUrl() {
        assertThatThrownBy(() -> StartupGuard.requireMysqlUrl("jdbc:postgresql://db:5432/payroll"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("payroll.db.url")
                .hasMessageContaining("PAYROLL_DB_URL")
                .hasMessageNotContaining("jdbc:postgresql");
    }

    @Test
    void rejectsBlankUrl() {
        assertThatThrownBy(() -> StartupGuard.requireMysqlUrl("  "))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("payroll.db.url");
    }

    @Test
    void acceptsMysqlUrl() {
        assertThat(StartupGuard.isMysqlUrl("jdbc:mysql://127.0.0.1:3306/payroll")).isTrue();
        assertThat(StartupGuard.requireMysqlUrl(" jdbc:mysql://db:3306/payroll "))
                .isEqualTo("jdbc:mysql://db:3306/payroll");
    }
}
