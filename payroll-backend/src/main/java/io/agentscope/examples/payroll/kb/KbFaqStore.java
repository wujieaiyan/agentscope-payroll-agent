package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbFaqMapper;
import io.agentscope.examples.payroll.db.mapper.KbFaqMapper.FaqCandidateRow;
import io.agentscope.examples.payroll.db.mapper.KbFaqMapper.FaqInsert;
import io.agentscope.examples.payroll.db.mapper.KbFaqMapper.FaqMatchRow;
import io.agentscope.examples.payroll.db.mapper.KbFaqMapper.FaqRow;
import io.agentscope.examples.payroll.db.mapper.KbFaqMapper.FaqTermRow;
import io.agentscope.examples.payroll.db.mapper.KbFaqMapper.TermInsert;
import io.agentscope.examples.payroll.kb.KbModels.Faq;
import io.agentscope.examples.payroll.kb.KbModels.FaqTerm;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

/** kb_faq 与 kb_faq_term 的 Mapper 存储。 */
@Repository
public class KbFaqStore {

    public record TermRef(long faqId, long seriesId, String termType, String termText) {}

    public record MatchedTerm(long faqId, long seriesId, String termType, String termText) {}

    public record CandidateTerm(
            long faqId,
            long seriesId,
            String termType,
            String termText,
            String normalizedTerm,
            String termHash) {}

    private final KbFaqMapper mapper;

    public KbFaqStore(KbFaqMapper mapper) {
        this.mapper = mapper;
    }

    public Optional<Faq> findById(long faqId, long seriesId) {
        try {
            return Optional.ofNullable(mapper.findFaqById(faqId, seriesId)).map(KbFaqStore::toFaq);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 FAQ 失败：" + e.getMessage(), e);
        }
    }

    public List<Faq> list(long seriesId, String keywordPattern, String status, int limit, int offset) {
        try {
            return mapper.listFaqs(seriesId, keywordPattern, status, limit, offset).stream()
                    .map(KbFaqStore::toFaq)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 FAQ 列表失败：" + e.getMessage(), e);
        }
    }

    public int count(long seriesId, String keywordPattern, String status) {
        try {
            return mapper.countFaqs(seriesId, keywordPattern, status);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计 FAQ 失败：" + e.getMessage(), e);
        }
    }

    public Faq insertFaq(Faq draft) {
        FaqInsert row =
                new FaqInsert(
                        draft.seriesId(),
                        draft.question(),
                        draft.answer(),
                        draft.status(),
                        draft.effectiveFrom(),
                        draft.effectiveTo(),
                        draft.createdBy(),
                        draft.updatedBy());
        try {
            mapper.insertFaq(row);
        } catch (DataAccessException e) {
            throw new IllegalStateException("创建 FAQ 失败：" + e.getMessage(), e);
        }
        return findById(row.getFaqId(), draft.seriesId()).orElseThrow();
    }

    public int updateFaq(long faqId, long seriesId, long expectedRevision, Faq updates) {
        try {
            return mapper.updateFaq(
                    faqId,
                    seriesId,
                    expectedRevision,
                    updates.question(),
                    updates.answer(),
                    updates.status(),
                    updates.effectiveFrom(),
                    updates.effectiveTo(),
                    updates.updatedBy());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新 FAQ 失败：" + e.getMessage(), e);
        }
    }

    public int deleteFaq(long faqId, long seriesId, long expectedRevision) {
        try {
            return mapper.deleteFaq(faqId, seriesId, expectedRevision);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除 FAQ 失败：" + e.getMessage(), e);
        }
    }

    public List<FaqTerm> findTermsByFaqIds(Collection<Long> faqIds) {
        if (faqIds == null || faqIds.isEmpty()) {
            return List.of();
        }
        try {
            return mapper.findTermsByFaqIds(faqIds).stream().map(KbFaqStore::toTerm).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 FAQ 词条失败：" + e.getMessage(), e);
        }
    }

    public void deleteTermsByFaq(long faqId) {
        try {
            mapper.deleteTermsByFaq(faqId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("删除 FAQ 词条失败：" + e.getMessage(), e);
        }
    }

    public void insertTerms(long seriesId, long faqId, List<FaqTerm> terms) {
        if (terms == null || terms.isEmpty()) {
            return;
        }
        List<TermInsert> rows = new ArrayList<>(terms.size());
        List<String> hashes = new ArrayList<>(terms.size());
        for (FaqTerm term : terms) {
            rows.add(
                    new TermInsert(
                            faqId,
                            seriesId,
                            term.termType(),
                            term.termText(),
                            term.normalizedTerm(),
                            term.termHash()));
            hashes.add(term.termHash());
        }
        try {
            mapper.insertTerms(rows);
        } catch (DuplicateKeyException e) {
            throw new KbFaqTermConflictException(seriesId, hashes, e);
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存 FAQ 词条失败：" + e.getMessage(), e);
        }
    }

    public List<TermRef> findTermsBySeriesAndHashes(long seriesId, Collection<String> hashes) {
        if (hashes == null || hashes.isEmpty()) {
            return List.of();
        }
        try {
            return mapper.findTermsBySeriesAndHashes(seriesId, hashes).stream()
                    .map(KbFaqStore::toTermRef)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 FAQ 词条失败：" + e.getMessage(), e);
        }
    }

    public List<MatchedTerm> findEffectiveTerms(
            Collection<Long> seriesIds, Collection<String> hashes, LocalDate today) {
        if (seriesIds == null
                || seriesIds.isEmpty()
                || hashes == null
                || hashes.isEmpty()) {
            return List.of();
        }
        try {
            return mapper.findEffectiveTermsByHashes(seriesIds, hashes, today).stream()
                    .map(KbFaqStore::toMatchedTerm)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 FAQ 精确词条失败：" + e.getMessage(), e);
        }
    }

    public int countEffectiveTerms(long seriesId, LocalDate today) {
        try {
            return mapper.countEffectiveTerms(seriesId, today);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计 FAQ 有效词条失败：" + e.getMessage(), e);
        }
    }

    public List<CandidateTerm> findEffectiveTermsBySeries(long seriesId, LocalDate today) {
        try {
            return mapper.findEffectiveTermsBySeries(seriesId, today).stream()
                    .map(KbFaqStore::toCandidateTerm)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询 FAQ 候选词条失败：" + e.getMessage(), e);
        }
    }

    public void deleteTermsBySeries(long seriesId) {
        try {
            mapper.deleteTermsBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理知识库 FAQ 词条失败：" + e.getMessage(), e);
        }
    }

    public void deleteFaqsBySeries(long seriesId) {
        try {
            mapper.deleteFaqsBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理知识库 FAQ 失败：" + e.getMessage(), e);
        }
    }

    /** 先删词条再删 FAQ 行，供系列删除的同一事务调用。 */
    public void deleteSeriesFaqs(long seriesId) {
        deleteTermsBySeries(seriesId);
        deleteFaqsBySeries(seriesId);
    }

    private static Faq toFaq(FaqRow row) {
        return new Faq(
                row.faqId(),
                row.seriesId(),
                row.question(),
                row.answer(),
                row.status(),
                row.effectiveFrom(),
                row.effectiveTo(),
                row.revision(),
                row.createdBy(),
                row.updatedBy(),
                row.createdAt(),
                row.updatedAt());
    }

    private static FaqTerm toTerm(FaqTermRow row) {
        return new FaqTerm(
                row.termId(),
                row.faqId(),
                row.seriesId(),
                row.termType(),
                row.termText(),
                row.normalizedTerm(),
                row.termHash(),
                row.createdAt());
    }

    private static TermRef toTermRef(FaqMatchRow row) {
        return new TermRef(row.faqId(), row.seriesId(), row.termType(), row.termText());
    }

    private static MatchedTerm toMatchedTerm(FaqMatchRow row) {
        return new MatchedTerm(row.faqId(), row.seriesId(), row.termType(), row.termText());
    }

    private static CandidateTerm toCandidateTerm(FaqCandidateRow row) {
        return new CandidateTerm(
                row.faqId(),
                row.seriesId(),
                row.termType(),
                row.termText(),
                row.normalizedTerm(),
                row.termHash());
    }
}
