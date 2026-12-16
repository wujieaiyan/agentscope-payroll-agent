package io.agentscope.examples.payroll;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** 共享 Flyway 迁移在真 MySQL 上从空库跑到最新，并能从既有版本快照继续升级。 */
@Tag("integration")
class SchemaMigrationTest {

    private static final String HISTORY = "`flyway_schema_history`";
    private static final int LATEST_VERSION_COUNT = 35;
    private static final int SNAPSHOT_VERSION_COUNT = 32;
    private static final int EXPECTED_TABLE_COUNT = 61;

    @Test
    @DisplayName("空 MySQL 库执行全部共享迁移，建出全部表与增量列")
    void emptyMysqlToLatest() throws Exception {
        PayrollDatabase database = MySqlTestDatabase.openDatabase("schema-empty");
        try (Connection connection = database.dataSource().getConnection()) {
            assertEquals(EXPECTED_TABLE_COUNT, tableCount(connection));
            assertColumn(connection, "chat_messages", "routing_json");
            assertColumn(connection, "chat_messages", "citations_json");
            assertColumn(connection, "chat_messages", "turn_id");
            assertColumn(connection, "chat_turns", "deadline_at");
            assertColumn(connection, "chat_turns", "heartbeat_at");
            assertColumn(connection, "chat_attachments", "extraction_meta");
            assertColumn(connection, "app_users", "must_change_password");
            assertColumn(connection, "audit_log", "write_result");
            assertColumn(connection, "dev_tasks", "finished_at");
            assertColumn(connection, "agent_definition", "payload_json");
            assertColumn(connection, "skill_definition", "resource_hash");
            assertColumn(connection, "skill_definition", "sort_order");
            assertColumn(connection, "skill_version", "body_md");
            assertColumn(connection, "skill_resource", "is_binary");
            assertColumn(connection, "skill_blob", "storage_location");
            assertColumn(connection, "chat_sessions", "context_through_message_id");
            assertTable(connection, "job_lease");
            assertTable(connection, "skill_data_state");
            assertColumn(connection, "skill_data_state", "observed_at");
            assertTable(connection, "skill_creation_origin");
            assertColumn(connection, "skill_creation_origin", "created_from");
            assertTable(connection, "prompt_definition");
            assertTable(connection, "prompt_version");
            assertTable(connection, "skill_publish_request");
            assertColumn(connection, "skill_publish_request", "pending_flag");
            assertTable(connection, "agent_eval_run");
            assertColumn(connection, "agent_eval_run", "report_json");
            assertColumn(connection, "kb_document", "effective_from");
            assertColumn(connection, "kb_document", "effective_to");
            assertColumn(connection, "kb_document", "version_label");
            assertColumn(connection, "kb_document", "content_version");
            assertColumn(connection, "account_employee_binding", "employee_id");
            assertColumn(connection, "account_employee_binding", "revision");
            assertColumn(connection, "payroll_runs", "send_token");
            assertColumn(connection, "payroll_runs", "send_started_at");
            assertTable(connection, "kb_es_sync");
            assertColumn(connection, "kb_es_sync", "desired_state");
            assertColumn(connection, "kb_es_sync", "revision");
            assertColumn(connection, "kb_es_sync", "sync_status");
            assertColumn(connection, "kb_es_sync", "next_retry_at");
            assertColumn(connection, "kb_es_sync", "lease_until");
            assertColumn(connection, "kb_es_sync", "failure_type");
            assertTable(connection, "kb_faq");
            assertColumn(connection, "kb_faq", "question");
            assertColumn(connection, "kb_faq", "answer");
            assertColumn(connection, "kb_faq", "status");
            assertColumn(connection, "kb_faq", "effective_from");
            assertColumn(connection, "kb_faq", "effective_to");
            assertColumn(connection, "kb_faq", "revision");
            assertTable(connection, "kb_faq_term");
            assertColumn(connection, "kb_faq_term", "term_type");
            assertColumn(connection, "kb_faq_term", "normalized_term");
            assertColumn(connection, "kb_faq_term", "term_hash");
            assertEquals(
                    1,
                    scalar(
                            connection,
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS"
                                    + " WHERE TABLE_SCHEMA = DATABASE()"
                                    + " AND LOWER(TABLE_NAME) = 'kb_faq_term'"
                                    + " AND LOWER(INDEX_NAME) = 'uk_kb_faq_term'"
                                    + " AND SEQ_IN_INDEX = 1"));
            assertEquals(
                    1,
                    scalar(
                            connection,
                            "SELECT COUNT(*) FROM INFORMATION_SCHEMA.STATISTICS"
                                    + " WHERE TABLE_SCHEMA = DATABASE()"
                                    + " AND LOWER(INDEX_NAME) = 'uk_chat_messages_turn'"));
            assertEquals(
                    LATEST_VERSION_COUNT,
                    scalar(
                            connection,
                            "SELECT COUNT(*) FROM " + HISTORY + " WHERE version IS NOT NULL"));
            assertEquals(
                    0,
                    scalar(connection, "SELECT COUNT(*) FROM " + HISTORY + " WHERE success = 0"));
        }
    }

    @Test
    @DisplayName("重复打开同一库复用迁移历史，不重复灌入演示数据")
    void reopeningReusesMigrationHistory() throws Exception {
        String schema = MySqlTestDatabase.createSchema("schema-reopen");
        MySqlTestDatabase.Conf conf = MySqlTestDatabase.conf();
        String url = MySqlTestDatabase.schemaUrl(schema);
        try {
            int seeded;
            PayrollDatabase first = PayrollDatabase.open(url, conf.user(), conf.password(), 2);
            try (Connection connection = first.dataSource().getConnection()) {
                seeded = scalar(connection, "SELECT COUNT(*) FROM employees");
            }
            first.close();

            PayrollDatabase second = PayrollDatabase.open(url, conf.user(), conf.password(), 2);
            try (Connection connection = second.dataSource().getConnection()) {
                assertTrue(seeded > 0, "演示员工应在首次初始化时写入");
                assertEquals(seeded, scalar(connection, "SELECT COUNT(*) FROM employees"));
                assertEquals(
                        LATEST_VERSION_COUNT,
                        scalar(
                                connection,
                                "SELECT COUNT(*) FROM " + HISTORY + " WHERE version IS NOT NULL"));
            }
            second.close();
        } finally {
            MySqlTestDatabase.dropSchema(schema);
        }
    }

    @Test
    @DisplayName("V32 快照库继续迁移到最新并保留既有数据")
    void upgradeFromV32Snapshot() throws Exception {
        String schema = MySqlTestDatabase.createSchema("schema-v32");
        MySqlTestDatabase.Conf conf = MySqlTestDatabase.conf();
        String url = MySqlTestDatabase.schemaUrl(schema);
        try {
            Flyway.configure()
                    .locations("classpath:db/migration/common")
                    .dataSource(url, conf.user(), conf.password())
                    .target("32")
                    .load()
                    .migrate();

            try (Connection connection =
                            DriverManager.getConnection(url, conf.user(), conf.password());
                    Statement statement = connection.createStatement()) {
                assertEquals(
                        SNAPSHOT_VERSION_COUNT,
                        scalar(
                                connection,
                                "SELECT COUNT(*) FROM " + HISTORY + " WHERE version IS NOT NULL"));
                statement.execute(
                        "INSERT INTO employees (employee_id, name, department, base_salary, hire_date)"
                                + " VALUES ('V32-MARKER', '既有员工', '财务部', 100000.00, '2026-01-01')");
                assertEquals(1, scalar(connection, "SELECT COUNT(*) FROM employees"));
            }

            PayrollDatabase database = PayrollDatabase.open(url, conf.user(), conf.password(), 2);
            try (Connection connection = database.dataSource().getConnection()) {
                assertEquals(
                        LATEST_VERSION_COUNT,
                        scalar(
                                connection,
                                "SELECT COUNT(*) FROM " + HISTORY + " WHERE version IS NOT NULL"));
                assertEquals(
                        0,
                        scalar(connection, "SELECT COUNT(*) FROM " + HISTORY + " WHERE success = 0"));
                assertEquals(
                        1,
                        scalar(
                                connection,
                                "SELECT COUNT(*) FROM employees WHERE employee_id = 'V32-MARKER'"),
                        "既有数据必须保留");
                assertTable(connection, "account_employee_binding");
                assertColumn(connection, "account_employee_binding", "revision");
                assertEquals(EXPECTED_TABLE_COUNT, tableCount(connection));
            }
            database.close();
        } finally {
            MySqlTestDatabase.dropSchema(schema);
        }
    }

    private static void assertTable(Connection connection, String table) throws SQLException {
        assertEquals(
                1,
                scalar(
                        connection,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES"
                                + " WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = '"
                                + table.toLowerCase()
                                + "'"),
                table);
    }

    private static int tableCount(Connection connection) throws SQLException {
        return scalar(
                connection,
                "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES"
                        + " WHERE TABLE_SCHEMA = DATABASE()"
                        + " AND LOWER(TABLE_NAME) <> 'flyway_schema_history'");
    }

    private static void assertColumn(Connection connection, String table, String column)
            throws SQLException {
        assertEquals(
                1,
                scalar(
                        connection,
                        "SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS"
                                + " WHERE TABLE_SCHEMA = DATABASE() AND LOWER(TABLE_NAME) = '"
                                + table.toLowerCase()
                                + "' AND LOWER(COLUMN_NAME) = '"
                                + column.toLowerCase()
                                + "'"),
                table + "." + column);
    }

    private static int scalar(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
