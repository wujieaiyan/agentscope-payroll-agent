package io.agentscope.examples.payroll.skill;

import io.agentscope.examples.payroll.db.mapper.SkillDataStateMapper;
import io.agentscope.examples.payroll.db.mapper.SkillDataStateMapper.SkillDataStateRow;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@code skill_data_state} 的库实现。表由 V24 建，只有两列时间戳有语义：
 * 沙箱给出的 {@code started_at/finished_at} 与本地观测时间 {@code observed_at}，
 * 后者决定后台刷新器多久之后再问一次沙箱。SQL 由 {@link SkillDataStateMapper} 承载。
 */
public final class JdbcSkillDataStateStore implements SkillDataStateStore {

    private final SkillDataStateMapper mapper;

    public JdbcSkillDataStateStore(SkillDataStateMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public Optional<SkillDataState> find(String skillId) {
        String normalized = SkillIds.normalize(skillId);
        return Optional.ofNullable(mapper.find(normalized)).map(JdbcSkillDataStateStore::toState);
    }

    @Override
    public Map<String, SkillDataState> findAll() {
        Map<String, SkillDataState> states = new LinkedHashMap<>();
        for (SkillDataStateRow row : mapper.findAll()) {
            states.put(row.skillId(), toState(row));
        }
        return states;
    }

    @Override
    public void upsert(SkillDataState state) {
        if (state == null) {
            return;
        }
        mapper.upsert(
                SkillIds.normalize(state.skillId()),
                state.status() == null ? SkillDataState.UNKNOWN : state.status(),
                state.sizeBytes(),
                state.exitCode(),
                state.startedAt(),
                state.finishedAt(),
                state.message() == null ? "" : state.message(),
                toDateTime(state.observedAt()));
    }

    @Override
    public void delete(String skillId) {
        mapper.delete(SkillIds.normalize(skillId));
    }

    @Override
    public List<SkillDataState> pendingBefore(long cutoffEpochMillis, int limit) {
        int capped = limit < 1 ? 1 : Math.min(limit, 100);
        List<SkillDataState> states = new ArrayList<>();
        for (SkillDataStateRow row : mapper.pendingBefore(toDateTime(cutoffEpochMillis), capped)) {
            states.add(toState(row));
        }
        return states;
    }

    private static SkillDataState toState(SkillDataStateRow row) {
        return new SkillDataState(
                row.skillId(),
                row.status(),
                row.sizeBytes(),
                row.exitCode(),
                row.startedAt(),
                row.finishedAt(),
                row.message() == null ? "" : row.message(),
                toEpochMillis(row.observedAt()));
    }

    private static LocalDateTime toDateTime(long epochMillis) {
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMillis), ZoneId.systemDefault());
    }

    private static long toEpochMillis(LocalDateTime value) {
        return value == null ? 0L : value.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }
}
