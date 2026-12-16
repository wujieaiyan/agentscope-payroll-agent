package io.agentscope.examples.payroll.config;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Spring 引导的数据库连接参数（{@code payroll.db.*}）。
 *
 * <p>与 {@link PayrollDatabase} 静态工厂使用的环境变量契约保持一致；Spring 容器内连接池由
 * {@link DataSourceConfiguration} 按这份配置创建，{@code PayrollDatabase} 不再自建池。
 */
@ConfigurationProperties(prefix = "payroll.db")
public class PayrollDbProperties {

    private String url = PayrollDatabase.DEFAULT_URL;
    private String user = "payroll";
    private String password = "payroll";
    private int poolSize = 16;

    public String getUrl() {
        return url;
    }

    public void setUrl(String url) {
        this.url = url;
    }

    public String getUser() {
        return user;
    }

    public void setUser(String user) {
        this.user = user;
    }

    public String getPassword() {
        return password;
    }

    public void setPassword(String password) {
        this.password = password;
    }

    public int getPoolSize() {
        return poolSize;
    }

    public void setPoolSize(int poolSize) {
        this.poolSize = poolSize;
    }
}
