package io.agentscope.examples.payroll.skill;

import io.agentscope.examples.payroll.db.mapper.SkillCreationOriginMapper;
import io.agentscope.examples.payroll.db.mapper.SkillCreationOriginMapper.OriginRow;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.Map;

/** {@code skill_creation_origin} 的库实现（V24）；SQL 由 {@link SkillCreationOriginMapper} 承载。 */
public final class JdbcSkillCreationOriginStore implements SkillCreationOriginStore {

    private final SkillCreationOriginMapper mapper;

    public JdbcSkillCreationOriginStore(SkillCreationOriginMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public void record(String skillId, String templateId, String operator) {
        mapper.upsert(
                SkillIds.normalize(skillId),
                templateId == null ? "" : templateId,
                operator == null || operator.isBlank() ? null : operator);
    }

    @Override
    public Map<String, Origin> origins() {
        Map<String, Origin> origins = new LinkedHashMap<>();
        for (OriginRow row : mapper.findAll()) {
            origins.put(
                    row.skillId(),
                    new Origin(
                            row.createdFrom(),
                            row.createdBy() == null ? "" : row.createdBy(),
                            toEpochMillis(row.createdAt())));
        }
        return origins;
    }

    @Override
    public void delete(String skillId) {
        mapper.delete(SkillIds.normalize(skillId));
    }

    private static long toEpochMillis(LocalDateTime value) {
        return value == null ? 0L : value.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}
