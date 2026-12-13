package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** {@code skill_creation_origin} 的语句边界：按技能主键覆盖，重复记录刷新创建时间。 */
public interface SkillCreationOriginMapper {

    record OriginRow(
            String skillId, String createdFrom, String createdBy, LocalDateTime createdAt) {}

    List<OriginRow> findAll();

    int upsert(
            @Param("skillId") String skillId,
            @Param("templateId") String templateId,
            @Param("operator") String operator);

    int delete(@Param("skillId") String skillId);
}
