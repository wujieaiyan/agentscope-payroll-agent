package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * {@code kb_faq} 与 {@code kb_faq_term} 的语句边界。
 *
 * <p>行记录只承载原始列；匹配时的有效性过滤（状态与生效日期）留在 SQL，规范化与打分在
 * {@code KbFaqMatcher}/{@code KbFaqService}，Mapper 不感知业务模型。
 */
public interface KbFaqMapper {

    record FaqRow(
            long faqId,
            long seriesId,
            String question,
            String answer,
            String status,
            LocalDate effectiveFrom,
            LocalDate effectiveTo,
            long revision,
            long createdBy,
            long updatedBy,
            Instant createdAt,
            Instant updatedAt) {}

    record FaqTermRow(
            long termId,
            long faqId,
            long seriesId,
            String termType,
            String termText,
            String normalizedTerm,
            String termHash,
            Instant createdAt) {}

    /** 精确/别名命中与冲突预检：只带定位词条与所属 FAQ 的字段。 */
    record FaqMatchRow(long faqId, long seriesId, String termType, String termText) {}

    /** 模糊候选：只读词条列，不取答案正文。 */
    record FaqCandidateRow(
            long faqId,
            long seriesId,
            String termType,
            String termText,
            String normalizedTerm,
            String termHash) {}

    /** 插入参数载体：自增主键 {@code faqId} 回填到这里。 */
    final class FaqInsert {

        private final long seriesId;
        private final String question;
        private final String answer;
        private final String status;
        private final LocalDate effectiveFrom;
        private final LocalDate effectiveTo;
        private final long createdBy;
        private final long updatedBy;
        private long faqId;

        public FaqInsert(
                long seriesId,
                String question,
                String answer,
                String status,
                LocalDate effectiveFrom,
                LocalDate effectiveTo,
                long createdBy,
                long updatedBy) {
            this.seriesId = seriesId;
            this.question = question;
            this.answer = answer;
            this.status = status;
            this.effectiveFrom = effectiveFrom;
            this.effectiveTo = effectiveTo;
            this.createdBy = createdBy;
            this.updatedBy = updatedBy;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public String getQuestion() {
            return question;
        }

        public String getAnswer() {
            return answer;
        }

        public String getStatus() {
            return status;
        }

        public LocalDate getEffectiveFrom() {
            return effectiveFrom;
        }

        public LocalDate getEffectiveTo() {
            return effectiveTo;
        }

        public long getCreatedBy() {
            return createdBy;
        }

        public long getUpdatedBy() {
            return updatedBy;
        }

        public long getFaqId() {
            return faqId;
        }

        public void setFaqId(long faqId) {
            this.faqId = faqId;
        }
    }

    /** 批量词条插入载体；{@code created_at} 由数据库默认值填充。 */
    final class TermInsert {

        private final long faqId;
        private final long seriesId;
        private final String termType;
        private final String termText;
        private final String normalizedTerm;
        private final String termHash;

        public TermInsert(
                long faqId,
                long seriesId,
                String termType,
                String termText,
                String normalizedTerm,
                String termHash) {
            this.faqId = faqId;
            this.seriesId = seriesId;
            this.termType = termType;
            this.termText = termText;
            this.normalizedTerm = normalizedTerm;
            this.termHash = termHash;
        }

        public long getFaqId() {
            return faqId;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public String getTermType() {
            return termType;
        }

        public String getTermText() {
            return termText;
        }

        public String getNormalizedTerm() {
            return normalizedTerm;
        }

        public String getTermHash() {
            return termHash;
        }
    }

    FaqRow findFaqById(@Param("faqId") long faqId, @Param("seriesId") long seriesId);

    List<FaqRow> listFaqs(
            @Param("seriesId") long seriesId,
            @Param("keywordPattern") String keywordPattern,
            @Param("status") String status,
            @Param("limit") int limit,
            @Param("offset") int offset);

    int countFaqs(
            @Param("seriesId") long seriesId,
            @Param("keywordPattern") String keywordPattern,
            @Param("status") String status);

    void insertFaq(FaqInsert row);

    int updateFaq(
            @Param("faqId") long faqId,
            @Param("seriesId") long seriesId,
            @Param("expectedRevision") long expectedRevision,
            @Param("question") String question,
            @Param("answer") String answer,
            @Param("status") String status,
            @Param("effectiveFrom") LocalDate effectiveFrom,
            @Param("effectiveTo") LocalDate effectiveTo,
            @Param("updatedBy") long updatedBy);

    int deleteFaq(
            @Param("faqId") long faqId,
            @Param("seriesId") long seriesId,
            @Param("expectedRevision") long expectedRevision);

    List<FaqTermRow> findTermsByFaqIds(@Param("faqIds") Collection<Long> faqIds);

    int insertTerms(@Param("terms") List<TermInsert> terms);

    int deleteTermsByFaq(@Param("faqId") long faqId);

    List<FaqMatchRow> findTermsBySeriesAndHashes(
            @Param("seriesId") long seriesId, @Param("hashes") Collection<String> hashes);

    List<FaqMatchRow> findEffectiveTermsByHashes(
            @Param("seriesIds") Collection<Long> seriesIds,
            @Param("hashes") Collection<String> hashes,
            @Param("today") LocalDate today);

    int countEffectiveTerms(@Param("seriesId") long seriesId, @Param("today") LocalDate today);

    List<FaqCandidateRow> findEffectiveTermsBySeries(
            @Param("seriesId") long seriesId, @Param("today") LocalDate today);

    int deleteTermsBySeries(@Param("seriesId") long seriesId);

    int deleteFaqsBySeries(@Param("seriesId") long seriesId);
}
