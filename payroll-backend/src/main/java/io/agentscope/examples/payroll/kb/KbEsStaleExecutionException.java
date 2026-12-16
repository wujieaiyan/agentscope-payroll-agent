package io.agentscope.examples.payroll.kb;

/** 本次同步执行已过期（revision 被更新、ES 版本更高或系列仍存活），不应覆盖或记失败。 */
public class KbEsStaleExecutionException extends RuntimeException {

    private final String code;

    public KbEsStaleExecutionException(String code) {
        super(code);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
