package io.agentscope.examples.payroll.kb;

/** ES 严格写路径的不可重试异常（映射、参数、向量等错误）。 */
public class KbEsPermanentException extends RuntimeException {

    private final String code;

    public KbEsPermanentException(String code) {
        super(code);
        this.code = code;
    }

    public KbEsPermanentException(String code, Throwable cause) {
        super(code, cause);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
