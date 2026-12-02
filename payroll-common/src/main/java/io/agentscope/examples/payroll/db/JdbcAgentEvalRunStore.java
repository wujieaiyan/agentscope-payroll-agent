package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.agent.AgentEvalRunStore;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** {@link AgentEvalRunStore} 的 H2（MODE=MySQL）/ MySQL 实现：只追加，不更新。 */
public final class JdbcAgentEvalRunStore implements AgentEvalRunStore {

    private static final String COLUMNS =
            "run_id, agent_id, agent_version_no, prompt_versions, suite, case_count, pass_count,"
                    + " token_in, token_out, duration_ms, status, created_by, created_at";

    private static final String SELECT_RECENT =
            "SELECT "
                    + COLUMNS
                    + " FROM agent_eval_run WHERE agent_id = ?"
                    + " ORDER BY created_at DESC, run_id DESC LIMIT ?";

    private static final String SELECT_BY_ID =
            "SELECT " + COLUMNS + ", report_json FROM agent_eval_run WHERE run_id = ?";

    private static final String SELECT_LATEST_BEFORE =
            "SELECT "
                    + COLUMNS
                    + ", report_json FROM agent_eval_run"
                    + " WHERE agent_id = ? AND suite = ? AND run_id <> ?"
                    + " ORDER BY created_at DESC, run_id DESC LIMIT 1";

    private static final String INSERT =
            """
            INSERT INTO agent_eval_run
                (agent_id, agent_version_no, prompt_versions, suite, case_count, pass_count,
                 token_in, token_out, duration_ms, status, report_json, created_by)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final PayrollDatabase database;

    public JdbcAgentEvalRunStore(PayrollDatabase database) {
        this.database = database;
    }

    @Override
    public long record(NewRun run) {
        try (Connection connection = database.connection();
                PreparedStatement statement =
                        connection.prepareStatement(INSERT, Statement.RETURN_GENERATED_KEYS)) {
            statement.setString(1, run.agentId());
            statement.setInt(2, run.agentVersionNo());
            statement.setString(3, run.promptVersions() == null ? "" : run.promptVersions());
            statement.setString(4, run.suite());
            statement.setInt(5, run.caseCount());
            statement.setInt(6, run.passCount());
            statement.setLong(7, run.tokenIn());
            statement.setLong(8, run.tokenOut());
            statement.setLong(9, run.durationMs());
            statement.setString(10, run.status());
            statement.setString(11, run.reportJson());
            statement.setString(12, run.createdBy());
            statement.executeUpdate();
            try (ResultSet keys = statement.getGeneratedKeys()) {
                if (keys.next()) {
                    return keys.getLong(1);
                }
            }
            throw new IllegalStateException("评测记录写入后未返回 run_id");
        } catch (SQLException e) {
            throw new IllegalStateException("写入评测记录失败：" + e.getMessage(), e);
        }
    }

    @Override
    public List<Run> recent(String agentId, int limit) {
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(SELECT_RECENT)) {
            statement.setString(1, agentId);
            statement.setInt(2, Math.max(1, limit));
            try (ResultSet rs = statement.executeQuery()) {
                List<Run> runs = new ArrayList<>();
                while (rs.next()) {
                    runs.add(read(rs, false));
                }
                return runs;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取评测记录失败：" + e.getMessage(), e);
        }
    }

    @Override
    public Optional<Run> find(long runId) {
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(SELECT_BY_ID)) {
            statement.setLong(1, runId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(read(rs, true)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取评测记录失败：" + e.getMessage(), e);
        }
    }

    @Override
    public Optional<Run> latestBefore(String agentId, String suite, long excludeRunId) {
        try (Connection connection = database.connection();
                PreparedStatement statement = connection.prepareStatement(SELECT_LATEST_BEFORE)) {
            statement.setString(1, agentId);
            statement.setString(2, suite);
            statement.setLong(3, excludeRunId);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? Optional.of(read(rs, true)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取上一次评测记录失败：" + e.getMessage(), e);
        }
    }

    private static Run read(ResultSet rs, boolean withReport) throws SQLException {
        LocalDateTime createdAt = rs.getTimestamp("created_at").toLocalDateTime();
        return new Run(
                rs.getLong("run_id"),
                rs.getString("agent_id"),
                rs.getInt("agent_version_no"),
                rs.getString("prompt_versions"),
                rs.getString("suite"),
                rs.getInt("case_count"),
                rs.getInt("pass_count"),
                rs.getLong("token_in"),
                rs.getLong("token_out"),
                rs.getLong("duration_ms"),
                rs.getString("status"),
                rs.getString("created_by"),
                createdAt,
                withReport ? rs.getString("report_json") : null);
    }
}
