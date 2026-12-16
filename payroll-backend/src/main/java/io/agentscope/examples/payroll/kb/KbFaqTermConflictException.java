package io.agentscope.examples.payroll.kb;

import java.util.List;

/**
 * 系列内 FAQ 词条唯一约束冲突的存储层信号。
 *
 * <p>由 {@link KbFaqStore} 在捕获 {@code DuplicateKeyException} 后抛出，仅用于事务内定位冲突词条；
 * 对外由写服务转换为 {@code PayrollConflictException}（409）。
 */
public class KbFaqTermConflictException extends RuntimeException {

    private final long seriesId;
    private final List<String> termHashes;

    public KbFaqTermConflictException(long seriesId, List<String> termHashes, Throwable cause) {
        super("FAQ 词条冲突", cause);
        this.seriesId = seriesId;
        this.termHashes = termHashes == null ? List.of() : List.copyOf(termHashes);
    }

    public long seriesId() {
        return seriesId;
    }

    public List<String> termHashes() {
        return termHashes;
    }
}
