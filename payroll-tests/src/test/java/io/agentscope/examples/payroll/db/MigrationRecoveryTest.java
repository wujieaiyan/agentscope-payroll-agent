package io.agentscope.examples.payroll.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * V23 是非事务 DDL：建到一半失败会留下「对象在、迁移记录没提交」的半成品。
 *
 * <p>恢复口径按规格执行：先清掉本迁移已建的全部对象 → {@code flyway repair} → 重跑整份脚本。
 * 不清理直接重跑必须因对象已存在而失败，否则「半成品自愈」就是假象。
 */
@Tag("integration")
class MigrationRecoveryTest {

    private static final String HISTORY = "`flyway_schema_history`";

    /** V23 建出的 19 条索引及其所属表，清理时必须一条不落，否则重跑还会撞。 */
    private static final Map<String, String> V23_INDEXES = v23Indexes();

    @Test
    @DisplayName("不清理半成品直接重跑会因对象已存在失败")
    void rerunWithoutCleanupFailsOnExistingObjects() throws Exception {
        String schema = MySqlTestDatabase.createSchema("recovery-dirty");
        String url = MySqlTestDatabase.schemaUrl(schema);
        MySqlTestDatabase.Conf conf = MySqlTestDatabase.conf();
        try {
            open(url, conf);
            simulatePartialV23(url, conf);

            IllegalStateException failure =
                    assertThrows(IllegalStateException.class, () -> open(url, conf));

            assertTrue(
                    failure.getMessage().contains("表结构迁移失败"),
                    "迁移失败必须走统一包装：实际 " + failure.getMessage());
        } finally {
            MySqlTestDatabase.dropSchema(schema);
        }
    }

    @Test
    @DisplayName("清掉半成品 + repair 后重跑成功并记录 V23")
    void cleanupRepairThenRerunSucceeds() throws Exception {
        String schema = MySqlTestDatabase.createSchema("recovery-fix");
        String url = MySqlTestDatabase.schemaUrl(schema);
        MySqlTestDatabase.Conf conf = MySqlTestDatabase.conf();
        try {
            open(url, conf);
            simulatePartialV23(url, conf);
            assertThrows(IllegalStateException.class, () -> open(url, conf));

            dropV23Objects(url, conf);
            Flyway.configure()
                    .locations(PayrollDatabase.MIGRATION_LOCATION)
                    .dataSource(url, conf.user(), conf.password())
                    .load()
                    .repair();

            open(url, conf);

            try (Connection connection =
                    DriverManager.getConnection(url, conf.user(), conf.password())) {
                assertEquals(19, v23IndexCount(connection), "重跑后 19 条索引应全部存在");
                assertTrue(tableExists(connection, "job_lease"), "job_lease 应由重跑建出");
                assertEquals(1, columnCount(connection, "chat_sessions", "context_through_message_id"));
                assertEquals(1, historyRows(connection, "23"), "V23 应记录为成功");
                assertEquals(1, historyRows(connection, "24"), "V24 应随重跑补记");
                assertEquals(1, historyRows(connection, "25"), "V25 应随重跑补记");
                assertEquals(1, historyRows(connection, "26"), "V26 应随重跑补记");
                assertEquals(1, historyRows(connection, "27"), "V27 应随重跑补记");
                assertEquals(1, historyRows(connection, "28"), "V28 应随重跑补记");
                assertEquals(1, historyRows(connection, "29"), "V29 应随重跑补记");
                assertEquals(1, historyRows(connection, "30"), "V30 应随重跑补记");
                assertEquals(1, historyRows(connection, "31"), "V31 应随重跑补记");
                assertEquals(1, historyRows(connection, "32"), "V32 应随重跑补记");
                assertEquals(1, historyRows(connection, "34"), "V34 应随重跑补记");
                assertEquals(1, historyRows(connection, "35"), "V35 应随重跑补记");
                assertEquals(1, historyRows(connection, "36"), "V36 应随重跑补记");
            }
        } finally {
            MySqlTestDatabase.dropSchema(schema);
        }
    }

    private static void open(String url, MySqlTestDatabase.Conf conf) {
        PayrollDatabase database = PayrollDatabase.open(url, conf.user(), conf.password(), 2);
        database.close();
    }

    /** 模拟非事务 DDL 中断：部分索引/表/列已落地，但 V23 迁移记录未提交。 */
    private static void simulatePartialV23(String url, MySqlTestDatabase.Conf conf)
            throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, conf.user(), conf.password());
                Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE job_lease");
            statement.execute("ALTER TABLE chat_messages DROP INDEX idx_chat_messages_created");
            statement.execute("ALTER TABLE chat_sessions DROP COLUMN context_through_message_id");
            // 排在 V23 之后的版本记录必须一起回退，否则 Flyway 会先报「23 未应用但后续版本已应用」
            // 的 out-of-order，测不到重跑。非幂等版本（V29、V30、V31）的对象在 dropV23Objects 中一并清理。
            statement.execute(
                    "DELETE FROM "
                            + HISTORY
                            + " WHERE `version` IN ('23', '24', '25', '26', '27', '28', '29', '30', '31', '32', '34', '35', '36')");
        }
    }

    /** 按规格清理本迁移已建的全部对象，再交给 repair 抹掉失败记录。 */
    private static void dropV23Objects(String url, MySqlTestDatabase.Conf conf)
            throws SQLException {
        try (Connection connection = DriverManager.getConnection(url, conf.user(), conf.password());
                Statement statement = connection.createStatement()) {
            for (Map.Entry<String, String> entry : V23_INDEXES.entrySet()) {
                dropIndexIfExists(connection, statement, entry.getValue(), entry.getKey());
            }
            statement.execute("DROP TABLE IF EXISTS job_lease");
            dropColumnIfExists(statement, connection, "chat_sessions", "context_through_message_id");
            // V29 不是幂等 DDL（MySQL 不支持 ADD COLUMN / CREATE INDEX IF NOT EXISTS），
            // 重跑前必须清掉它建出的列与唯一索引。
            dropIndexIfExists(connection, statement, "chat_turns", "uk_chat_turns_request");
            dropColumnIfExists(statement, connection, "chat_turns", "client_request_id");
            // V30 同样是 ADD COLUMN，重跑前必须清掉，否则列已存在导致失败。
            dropColumnIfExists(statement, connection, "chat_sessions", "agent_definition_sig");
            // V31 为知识库文档时效字段，四个 ADD COLUMN 均非幂等，需一并清理。
            dropColumnIfExists(statement, connection, "kb_document", "effective_from");
            dropColumnIfExists(statement, connection, "kb_document", "effective_to");
            dropColumnIfExists(statement, connection, "kb_document", "version_label");
            dropColumnIfExists(statement, connection, "kb_document", "content_version");
            // V32 为 CREATE TABLE，重跑前必须整表删除。
            statement.execute("DROP TABLE IF EXISTS account_employee_binding");
            // V34 为 ADD COLUMN + CREATE INDEX，重跑前必须清掉列与索引。
            dropIndexIfExists(connection, statement, "payroll_runs", "idx_payroll_runs_send_token");
            dropColumnIfExists(statement, connection, "payroll_runs", "send_token");
            dropColumnIfExists(statement, connection, "payroll_runs", "send_started_at");
            // V35 为 CREATE TABLE，重跑前必须整表删除。
            statement.execute("DROP TABLE IF EXISTS kb_es_sync");
            // V36 为 CREATE TABLE，重跑前必须整表删除（先词条表再 FAQ 表）。
            statement.execute("DROP TABLE IF EXISTS kb_faq_term");
            statement.execute("DROP TABLE IF EXISTS kb_faq");
        }
    }

    private static void dropIndexIfExists(
            Connection connection, Statement statement, String table, String index)
            throws SQLException {
        if (scalar(
                        connection,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS"
                                + " WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = '"
                                + table.toLowerCase()
                                + "' AND LOWER(INDEX_NAME) = '"
                                + index.toLowerCase()
                                + "'")
                > 0) {
            statement.execute("ALTER TABLE " + table + " DROP INDEX " + index);
        }
    }

    private static void dropColumnIfExists(
            Statement statement, Connection connection, String table, String column)
            throws SQLException {
        if (columnCount(connection, table, column) > 0) {
            statement.execute("ALTER TABLE " + table + " DROP COLUMN " + column);
        }
    }

    private static Map<String, String> v23Indexes() {
        Map<String, String> indexes = new LinkedHashMap<>();
        indexes.put("idx_chat_turns_started", "chat_turns");
        indexes.put("idx_chat_messages_created", "chat_messages");
        indexes.put("idx_chat_sessions_created", "chat_sessions");
        indexes.put("idx_chat_attachments_created", "chat_attachments");
        indexes.put("idx_chat_tool_traces_created", "chat_tool_traces");
        indexes.put("idx_chat_feedback_created", "chat_feedback");
        indexes.put("idx_chat_action_proposals_message", "chat_action_proposals");
        indexes.put("idx_chat_action_proposals_created", "chat_action_proposals");
        indexes.put("idx_llm_usage_plane_time", "llm_usage");
        indexes.put("idx_llm_usage_agent_time", "llm_usage");
        indexes.put("idx_llm_usage_time_id", "llm_usage");
        indexes.put("idx_agent_team_runs_created", "agent_team_runs");
        indexes.put("idx_kb_chunk_series_seq", "kb_chunk");
        indexes.put("idx_kb_document_series_updated", "kb_document");
        indexes.put("idx_kb_document_series_dir_updated", "kb_document");
        indexes.put("idx_kb_task_log_created", "kb_task_log");
        indexes.put("idx_kb_task_status_created", "kb_ingest_task");
        indexes.put("idx_audit_result_time", "audit_log");
        indexes.put("idx_profile_extractions_updated", "user_profile_extractions");
        return indexes;
    }

    private static int v23IndexCount(Connection connection) throws SQLException {
        List<String> names = new ArrayList<>(V23_INDEXES.keySet());
        StringBuilder sql =
                new StringBuilder(
                        "SELECT COUNT(DISTINCT INDEX_NAME) FROM INFORMATION_SCHEMA.STATISTICS"
                                + " WHERE TABLE_SCHEMA = DATABASE() AND LOWER(INDEX_NAME) IN (");
        for (int i = 0; i < names.size(); i++) {
            sql.append(i == 0 ? "" : ",").append("'").append(names.get(i).toLowerCase()).append("'");
        }
        sql.append(")");
        return scalar(connection, sql.toString());
    }

    private static boolean tableExists(Connection connection, String table) throws SQLException {
        return scalar(
                        connection,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES"
                                + " WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = '"
                                + table.toLowerCase()
                                + "'")
                == 1;
    }

    private static int columnCount(Connection connection, String table, String column)
            throws SQLException {
        return scalar(
                connection,
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                        + " WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = '"
                        + table.toLowerCase()
                        + "' AND LOWER(COLUMN_NAME) = '"
                        + column.toLowerCase()
                        + "'");
    }

    private static int historyRows(Connection connection, String version) throws SQLException {
        return scalar(
                connection,
                "SELECT COUNT(*) FROM "
                        + HISTORY
                        + " WHERE `version` = '"
                        + version
                        + "' AND `success` = 1");
    }

    private static int scalar(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
