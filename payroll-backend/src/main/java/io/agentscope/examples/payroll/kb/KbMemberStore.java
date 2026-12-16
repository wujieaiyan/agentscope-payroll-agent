package io.agentscope.examples.payroll.kb;

import io.agentscope.examples.payroll.db.mapper.KbMemberMapper;
import io.agentscope.examples.payroll.db.mapper.KbMemberMapper.MemberInsert;
import io.agentscope.examples.payroll.db.mapper.KbMemberMapper.MemberRow;
import io.agentscope.examples.payroll.kb.KbEnums.KbRole;
import io.agentscope.examples.payroll.kb.KbEnums.SubjectType;
import io.agentscope.examples.payroll.kb.KbModels.Member;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Repository;

/** kb_member 的持久化；用户与部门成员共用一张表，SQL 在 {@link KbMemberMapper}。 */
@Repository
public class KbMemberStore {

    private final KbMemberMapper mapper;

    public KbMemberStore(KbMemberMapper mapper) {
        this.mapper = mapper;
    }

    public List<Member> findBySeries(long seriesId) {
        try {
            return mapper.findBySeries(seriesId).stream()
                    .map(KbMemberStore::toMember)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库成员失败：" + e.getMessage(), e);
        }
    }

    public List<Member> findBySubject(SubjectType type, long subjectId) {
        try {
            return mapper.findBySubject(type.name(), subjectId).stream()
                    .map(KbMemberStore::toMember)
                    .toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库成员失败：" + e.getMessage(), e);
        }
    }

    public Optional<Member> findOne(long seriesId, SubjectType type, long subjectId) {
        try {
            return Optional.ofNullable(mapper.findOne(seriesId, type.name(), subjectId))
                    .map(KbMemberStore::toMember);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库成员失败：" + e.getMessage(), e);
        }
    }

    public Member upsert(long seriesId, SubjectType type, long subjectId, KbRole role, long grantedBy) {
        Optional<Member> existing = findOne(seriesId, type, subjectId);
        Instant now = Instant.now();
        try {
            if (existing.isPresent()) {
                mapper.updateRole(existing.get().id(), role.name(), now);
                return findOne(seriesId, type, subjectId).orElseThrow();
            }
            mapper.insert(
                    new MemberInsert(
                            seriesId, type.name(), subjectId, role.name(), grantedBy, now, now));
            return findOne(seriesId, type, subjectId).orElseThrow();
        } catch (DataAccessException e) {
            throw new IllegalStateException("保存知识库成员失败：" + e.getMessage(), e);
        }
    }

    public Optional<Member> findById(long memberId, long seriesId) {
        try {
            return Optional.ofNullable(mapper.findById(memberId, seriesId))
                    .map(KbMemberStore::toMember);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询知识库成员失败：" + e.getMessage(), e);
        }
    }

    public void updateRole(long memberId, KbRole role) {
        try {
            mapper.updateRole(memberId, role.name(), Instant.now());
        } catch (DataAccessException e) {
            throw new IllegalStateException("更新成员角色失败：" + e.getMessage(), e);
        }
    }

    public void delete(long memberId) {
        try {
            mapper.delete(memberId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("移除成员失败：" + e.getMessage(), e);
        }
    }

    public void deleteBySeries(long seriesId) {
        try {
            mapper.deleteBySeries(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("清理知识库成员失败：" + e.getMessage(), e);
        }
    }

    public long countAdmins(long seriesId) {
        try {
            return mapper.countAdmins(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计管理员失败：" + e.getMessage(), e);
        }
    }

    public long countOwners(long seriesId) {
        try {
            return mapper.countOwners(seriesId);
        } catch (DataAccessException e) {
            throw new IllegalStateException("统计 owner 失败：" + e.getMessage(), e);
        }
    }

    private static Member toMember(MemberRow row) {
        return new Member(
                row.memberId(),
                row.seriesId(),
                SubjectType.parse(row.subjectType(), SubjectType.USER),
                row.subjectId(),
                KbRole.parse(row.memberRole(), KbRole.READER),
                row.grantedBy(),
                row.createdAt(),
                row.updatedAt());
    }
}
