package io.agentscope.examples.payroll.db.mapper;

import java.time.Instant;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * kb_member 的语句边界；用户与部门成员共用一张表。
 *
 * <p>行记录只承载原始列：{@code SubjectType}/{@code KbRole} 的解析与默认值留在
 * {@code KbMemberStore}，Mapper 不理解这些领域枚举。
 */
public interface KbMemberMapper {

    record MemberRow(
            long memberId,
            long seriesId,
            String subjectType,
            long subjectId,
            String memberRole,
            long grantedBy,
            Instant createdAt,
            Instant updatedAt) {}

    /** 插入参数载体：record 不可变，自增主键 {@code memberId} 回填到这里。 */
    final class MemberInsert {

        private final long seriesId;
        private final String subjectType;
        private final long subjectId;
        private final String memberRole;
        private final long grantedBy;
        private final Instant createdAt;
        private final Instant updatedAt;
        private Long memberId;

        public MemberInsert(
                long seriesId,
                String subjectType,
                long subjectId,
                String memberRole,
                long grantedBy,
                Instant createdAt,
                Instant updatedAt) {
            this.seriesId = seriesId;
            this.subjectType = subjectType;
            this.subjectId = subjectId;
            this.memberRole = memberRole;
            this.grantedBy = grantedBy;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public long getSeriesId() {
            return seriesId;
        }

        public String getSubjectType() {
            return subjectType;
        }

        public long getSubjectId() {
            return subjectId;
        }

        public String getMemberRole() {
            return memberRole;
        }

        public long getGrantedBy() {
            return grantedBy;
        }

        public Instant getCreatedAt() {
            return createdAt;
        }

        public Instant getUpdatedAt() {
            return updatedAt;
        }

        public Long getMemberId() {
            return memberId;
        }

        public void setMemberId(Long memberId) {
            this.memberId = memberId;
        }
    }

    List<MemberRow> findBySeries(@Param("seriesId") long seriesId);

    List<MemberRow> findBySubject(
            @Param("subjectType") String subjectType, @Param("subjectId") long subjectId);

    MemberRow findOne(
            @Param("seriesId") long seriesId,
            @Param("subjectType") String subjectType,
            @Param("subjectId") long subjectId);

    MemberRow findById(@Param("memberId") long memberId, @Param("seriesId") long seriesId);

    int insert(MemberInsert row);

    int updateRole(
            @Param("memberId") long memberId,
            @Param("memberRole") String memberRole,
            @Param("updatedAt") Instant updatedAt);

    int delete(@Param("memberId") long memberId);

    int deleteBySeries(@Param("seriesId") long seriesId);

    long countAdmins(@Param("seriesId") long seriesId);

    long countOwners(@Param("seriesId") long seriesId);
}
