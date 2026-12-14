package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.agent.AgentEvalRunStore;
import io.agentscope.examples.payroll.db.mapper.AgentEvalRunMapper;
import io.agentscope.examples.payroll.db.mapper.AgentEvalRunMapper.RunInsert;
import io.agentscope.examples.payroll.db.mapper.AgentEvalRunMapper.RunRow;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;

/** {@link AgentEvalRunStore} 的 H2（MODE=MySQL）/ MySQL 实现：只追加，不更新。 */
public final class JdbcAgentEvalRunStore implements AgentEvalRunStore {

    private final AgentEvalRunMapper mapper;

    public JdbcAgentEvalRunStore(AgentEvalRunMapper mapper) {
        this.mapper = mapper;
    }

    @Override
    public long record(NewRun run) {
        RunInsert insert =
                new RunInsert(
                        run.agentId(),
                        run.agentVersionNo(),
                        run.promptVersions() == null ? "" : run.promptVersions(),
                        run.suite(),
                        run.caseCount(),
                        run.passCount(),
                        run.tokenIn(),
                        run.tokenOut(),
                        run.durationMs(),
                        run.status(),
                        run.reportJson(),
                        run.createdBy());
        try {
            mapper.insert(insert);
        } catch (DataAccessException e) {
            throw new IllegalStateException("写入评测记录失败：" + e.getMessage(), e);
        }
        if (insert.runId() <= 0) {
            throw new IllegalStateException("评测记录写入后未返回 run_id");
        }
        return insert.runId();
    }

    @Override
    public List<Run> recent(String agentId, int limit) {
        List<Run> runs = new ArrayList<>();
        for (RunRow row : mapper.recent(agentId, Math.max(1, limit))) {
            runs.add(map(row));
        }
        return runs;
    }

    @Override
    public Optional<Run> find(long runId) {
        return Optional.ofNullable(mapper.find(runId)).map(JdbcAgentEvalRunStore::map);
    }

    @Override
    public Optional<Run> latestBefore(String agentId, String suite, long excludeRunId) {
        return Optional.ofNullable(mapper.latestBefore(agentId, suite, excludeRunId))
                .map(JdbcAgentEvalRunStore::map);
    }

    private static Run map(RunRow row) {
        return new Run(
                row.runId(),
                row.agentId(),
                row.agentVersionNo(),
                row.promptVersions(),
                row.suite(),
                row.caseCount(),
                row.passCount(),
                row.tokenIn(),
                row.tokenOut(),
                row.durationMs(),
                row.status(),
                row.createdBy(),
                row.createdAt(),
                row.reportJson());
    }
}
