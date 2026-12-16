package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.kb.KbFaqStore.TermRef;
import io.agentscope.examples.payroll.kb.KbModels.Faq;
import io.agentscope.examples.payroll.kb.KbModels.FaqTerm;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * FAQ 写入的单一事务边界：FAQ 行与词条的增删改在同一事务提交。
 *
 * <p>只做数据库读写；校验、审计快照与日志在调用方（{@link KbFaqService}）事务外执行。
 */
@Service
public class KbFaqWriteService {

    private final KbFaqStore store;

    public KbFaqWriteService(KbFaqStore store) {
        this.store = store;
    }

    @Transactional
    public long create(Faq draft, List<FaqTerm> terms) {
        try {
            Faq created = store.insertFaq(draft);
            store.insertTerms(draft.seriesId(), created.id(), terms);
            return created.id();
        } catch (KbFaqTermConflictException e) {
            throw conflictOf(draft.seriesId(), e);
        }
    }

    @Transactional
    public void update(
            long faqId, long seriesId, long expectedRevision, Faq updates, List<FaqTerm> terms) {
        requireRevision(faqId, seriesId, expectedRevision);
        int updated = store.updateFaq(faqId, seriesId, expectedRevision, updates);
        if (updated == 0) {
            Faq latest =
                    store.findById(faqId, seriesId)
                            .orElseThrow(() -> new PayrollException("FAQ 不存在"));
            throw revisionConflict(latest.revision());
        }
        store.deleteTermsByFaq(faqId);
        try {
            store.insertTerms(seriesId, faqId, terms);
        } catch (KbFaqTermConflictException e) {
            throw conflictOf(seriesId, e);
        }
    }

    @Transactional
    public void delete(long faqId, long seriesId, long expectedRevision) {
        requireRevision(faqId, seriesId, expectedRevision);
        store.deleteTermsByFaq(faqId);
        int deleted = store.deleteFaq(faqId, seriesId, expectedRevision);
        if (deleted == 0) {
            Faq latest =
                    store.findById(faqId, seriesId)
                            .orElseThrow(() -> new PayrollException("FAQ 不存在"));
            throw revisionConflict(latest.revision());
        }
    }

    private void requireRevision(long faqId, long seriesId, long expectedRevision) {
        Faq current =
                store.findById(faqId, seriesId)
                        .orElseThrow(() -> new PayrollException("FAQ 不存在"));
        if (current.revision() != expectedRevision) {
            throw revisionConflict(current.revision());
        }
    }

    private static PayrollConflictException revisionConflict(long currentRevision) {
        return new PayrollConflictException(
                "FAQ 已被其他用户修改，请刷新后重试", String.valueOf(currentRevision));
    }

    private RuntimeException conflictOf(long seriesId, KbFaqTermConflictException e) {
        List<TermRef> refs = store.findTermsBySeriesAndHashes(seriesId, e.termHashes());
        if (!refs.isEmpty()) {
            TermRef ref = refs.get(0);
            return new PayrollConflictException(
                    "词条已存在：" + ref.termText() + "（所属 FAQ #" + ref.faqId() + "）");
        }
        return new PayrollConflictException("词条已存在，请刷新后重试");
    }
}
