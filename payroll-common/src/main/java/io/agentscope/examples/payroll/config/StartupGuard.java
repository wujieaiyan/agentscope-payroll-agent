package io.agentscope.examples.payroll.config;

/**
 * 数据库连接串校验（M7）：运行时只支持 MySQL。
 *
 * <p>错误信息只打印配置键，不回显 URL 或密码，避免把凭据写进启动日志。
 */
public final class StartupGuard {

    private static final String MYSQL_PREFIX = "jdbc:mysql:";

    private StartupGuard() {
    }

    public static boolean isMysqlUrl(String url) {
        return url != null && url.trim().startsWith(MYSQL_PREFIX);
    }

    /**
     * 返回校验通过的 MySQL JDBC URL；空值或非 {@code jdbc:mysql:} 直接失败。
     */
    public static String requireMysqlUrl(String url) {
        if (!isMysqlUrl(url)) {
            throw new IllegalStateException(
                    "数据库 URL 必须为 MySQL 连接串（payroll.db.url / PAYROLL_DB_URL 需以 jdbc:mysql: 开头）");
        }
        return url.trim();
    }
}
