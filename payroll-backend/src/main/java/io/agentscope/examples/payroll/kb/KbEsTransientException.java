package io.agentscope.examples.payroll.kb;

/** ES 严格写路径的可重试异常；{@code global=true} 表示整体不可用，false 表示单文档/单请求可重试。 */
public class KbEsTransientException extends RuntimeException {

    private final String code;
    private final boolean global;

    public KbEsTransientException(String code, boolean global) {
        super(code);
        this.code = code;
        this.global = global;
    }

    public KbEsTransientException(String code, boolean global, Throwable cause) {
        super(code, cause);
        this.code = code;
        this.global = global;
    }

    public String code() {
        return code;
    }

    public boolean global() {
        return global;
    }
}
