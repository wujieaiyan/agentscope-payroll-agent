package io.agentscope.examples.payroll.skill;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.agentscope.examples.payroll.db.PayrollDatabase;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollException;
import io.agentscope.examples.payroll.domain.PayrollForbiddenException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.agentscope.examples.payroll.db.support.MySqlTestDatabase;
import org.junit.jupiter.api.Tag;

/**
 * 技能发布双人复核（G4）的库层契约：暂存只追加版本不动指针，审批才是前移指针 + bump revision 的那一步。
 *
 * <p>这些断言必须直连库来确认——{@code detail()} 读的是指针指向的版本，只靠 DTO 看不出「待审版本
 * 已进库但线上未生效」，也看不出参数化编辑有没有悄悄追加重复版本行。
 */
@Tag("integration")
class JdbcSkillStorePublishTest {

    private static final String RULES = "先取员工档案与考勤，再按参保城市政策测算，最后输出可复核的明细与依据。";

    private static final String AUTHOR = "alice";

    private static final String REVIEWER = "bob";

    @TempDir Path blobRoot;

    private PayrollDatabase database;
    private JdbcSkillStore store;
    private SimpleMeterRegistry registry;

    @BeforeEach
    void setUp() {
        // Gauge 只注册进 composite 时没有可读的子 registry；挂一个 Simple 子实例才拿得到值。
        registry = new SimpleMeterRegistry();
        Metrics.globalRegistry.add(registry);
        database = MySqlTestDatabase.openDatabase("jdbc-skill-publish-" + System.nanoTime());
        LocalDiskSkillBlobStore blobs = new LocalDiskSkillBlobStore(blobRoot.toString(), 1024 * 1024);
        store = new JdbcSkillStore(database, blobs, SkillFileSettings.defaults());
    }

    @AfterEach
    void tearDown() {
        Metrics.globalRegistry.remove(registry);
    }

    @Test
    @DisplayName("暂存追加版本但不动指针与 revision；审批通过才前移指针并 bump revision")
    void stageKeepsPointerUntilApproved() throws Exception {
        store.create("pub-helper", "初始描述", body("初版"), false);
        JdbcSkillStore.Row before = row("pub-helper");
        assertEquals(1, before.revision());

        SkillPublishRequest staged = stage("pub-helper", "待审描述", body("二版"), true, AUTHOR);
        assertEquals(SkillPublishRequest.PENDING, staged.state());
        assertEquals(2, staged.targetVersionNo());
        assertEquals(1, staged.currentVersionNo());
        assertEquals(AUTHOR, staged.submittedBy());
        assertEquals(String.valueOf(before.revision()), staged.revision());
        // 版本行已进库（可预览、可 diff），但指针仍指着旧版本：运行期读不到待审正文。
        assertEquals(2, scalar("SELECT COUNT(*) FROM skill_version WHERE skill_id='pub-helper'"));
        JdbcSkillStore.Row during = row("pub-helper");
        assertEquals(before.versionId(), during.versionId());
        assertEquals(before.revision(), during.revision());
        assertEquals(body("初版"), store.bodyOf(during));
        assertEquals("初始描述", during.description());
        assertFalse(during.executionEnabled());
        assertEquals(List.of(staged.requestId()), requestIds());
        assertEquals(1, pendingGauge(), "暂存后待审计数应变为 1");

        SkillPublishRequest approved =
                store.approvePublish(
                        staged.requestId(), String.valueOf(during.revision()), REVIEWER);
        assertEquals(SkillPublishRequest.APPROVED, approved.state());
        assertEquals(REVIEWER, approved.reviewedBy());

        JdbcSkillStore.Row after = row("pub-helper");
        assertNotEquals(before.versionId(), after.versionId(), "审批必须把指针前移到待审版本");
        assertEquals(2, after.revision(), "bump revision 是运行期重载定义行的前提");
        assertEquals(body("二版"), store.bodyOf(after));
        assertEquals("待审描述", after.description());
        assertTrue(after.executionEnabled());
        SkillDetail detail = store.detail("pub-helper");
        assertEquals(body("二版"), detail.content());
        assertEquals(2, detail.versionNo());
        assertTrue(store.publishRequests().isEmpty(), "审批通过后不能再挂待审");
        assertEquals(0, pendingGauge());
    }

    @Test
    @DisplayName("驳回必须写原因、不改指针与 revision；已处理请求不能再次审批")
    void rejectKeepsCurrentVersion() throws Exception {
        store.create("rej-helper", "初始描述", body("初版"), false);
        JdbcSkillStore.Row before = row("rej-helper");
        SkillPublishRequest staged = stage("rej-helper", "待审描述", body("二版"), false, AUTHOR);

        assertThrows(
                PayrollException.class,
                () -> store.rejectPublish(staged.requestId(), REVIEWER, "  "),
                "驳回不能不带原因");
        assertThrows(
                PayrollForbiddenException.class,
                () -> store.rejectPublish(staged.requestId(), AUTHOR, "自己驳自己"));

        SkillPublishRequest rejected =
                store.rejectPublish(staged.requestId(), REVIEWER, "数字口径不对");
        assertEquals(SkillPublishRequest.REJECTED, rejected.state());
        assertEquals("数字口径不对", rejected.reviewNote());

        JdbcSkillStore.Row after = row("rej-helper");
        assertEquals(before.versionId(), after.versionId());
        assertEquals(before.revision(), after.revision());
        assertEquals(body("初版"), store.bodyOf(after));
        assertTrue(store.publishRequests().isEmpty());
        assertThrows(
                PayrollNotFoundException.class,
                () -> store.approvePublish(staged.requestId(), String.valueOf(after.revision()), REVIEWER),
                "驳回后的请求不能再被审批");
    }

    @Test
    @DisplayName("只有提交人能撤回；撤回后指针不动，待审名额释放")
    void withdrawOnlyBySubmitter() throws Exception {
        store.create("wd-helper", "初始描述", body("初版"), false);
        JdbcSkillStore.Row before = row("wd-helper");
        SkillPublishRequest staged = stage("wd-helper", "待审描述", body("二版"), false, AUTHOR);

        assertThrows(
                PayrollForbiddenException.class,
                () -> store.withdrawPublish(staged.requestId(), REVIEWER),
                "复核人不能替提交人撤回");

        SkillPublishRequest withdrawn = store.withdrawPublish(staged.requestId(), AUTHOR);
        assertEquals(SkillPublishRequest.WITHDRAWN, withdrawn.state());
        JdbcSkillStore.Row after = row("wd-helper");
        assertEquals(before.versionId(), after.versionId());
        assertEquals(before.revision(), after.revision());
        assertTrue(store.publishRequests().isEmpty());
        assertEquals(0, pendingGauge());
    }

    @Test
    @DisplayName("提交人不能审批自己的请求，请求仍保持待审")
    void submitterCannotApproveOwnRequest() throws Exception {
        store.create("self-helper", "初始描述", body("初版"), false);
        SkillPublishRequest staged = stage("self-helper", "待审描述", body("二版"), false, AUTHOR);
        String revision = String.valueOf(row("self-helper").revision());

        assertThrows(
                PayrollForbiddenException.class,
                () -> store.approvePublish(staged.requestId(), revision, AUTHOR));
        assertEquals(SkillPublishRequest.PENDING, store.publishRequests().get(0).state());
        assertEquals(body("初版"), store.bodyOf(row("self-helper")));
    }

    @Test
    @DisplayName("重复提交复用同一条待审请求并指向最新版本，审批直接落到最后一版")
    void restageReusesSinglePendingRequest() throws Exception {
        store.create("re-helper", "初始描述", body("初版"), false);
        SkillPublishRequest first = stage("re-helper", "待审一", body("二版"), false, AUTHOR);
        SkillPublishRequest second = stage("re-helper", "待审二", body("三版"), false, AUTHOR);

        assertEquals(first.requestId(), second.requestId(), "同一技能同一时刻只能有一条待审");
        assertEquals(1, store.publishRequests().size());
        assertEquals(3, second.targetVersionNo());
        assertEquals(3, scalar("SELECT COUNT(*) FROM skill_version WHERE skill_id='re-helper'"));
        assertEquals(body("初版"), store.bodyOf(row("re-helper")));

        store.approvePublish(second.requestId(), String.valueOf(row("re-helper").revision()), REVIEWER);
        SkillDetail detail = store.detail("re-helper");
        assertEquals(body("三版"), detail.content());
        assertEquals(3, detail.versionNo());
        assertEquals("待审二", detail.description());
    }

    @Test
    @DisplayName("只改描述/执行开关时不追加版本行，审批靠 bump revision 让运行期重载")
    void metadataOnlyChangeStagesWithoutNewVersion() throws Exception {
        store.create("meta-helper", "初始描述", body("同一正文"), false);
        JdbcSkillStore.Row before = row("meta-helper");

        SkillPublishRequest staged = stage("meta-helper", "换个描述", body("同一正文"), true, AUTHOR);
        assertEquals(1, staged.targetVersionNo(), "正文未变，目标版本就是当前版本");
        assertEquals(1, scalar("SELECT COUNT(*) FROM skill_version WHERE skill_id='meta-helper'"));
        assertEquals(before.versionId(), row("meta-helper").versionId());

        JdbcSkillStore.Row approvedRow =
                approve(staged, String.valueOf(row("meta-helper").revision()));
        assertEquals(before.versionId(), approvedRow.versionId(), "不重复追加版本行");
        assertEquals(2, approvedRow.revision());
        assertEquals("换个描述", approvedRow.description());
        assertTrue(approvedRow.executionEnabled());
        assertEquals(0, approvedRow.resourceCount());
    }

    @Test
    @DisplayName("无实际变更的提交被拒绝；过期 revision 提交返回 409")
    void stageValidatesChangeAndRevision() {
        store.create("chk-helper", "初始描述", body("初版"), false);
        String revision = String.valueOf(row("chk-helper").revision());

        PayrollException noChange =
                assertThrows(
                        PayrollException.class,
                        () -> store.stagePublish("chk-helper", "初始描述", body("初版"), false, revision, "", AUTHOR));
        assertTrue(noChange.getMessage().contains("没有可提交的变更"), noChange.getMessage());

        PayrollConflictException stale =
                assertThrows(
                        PayrollConflictException.class,
                        () -> stageWithRevision("chk-helper", body("二版"), String.valueOf(Long.parseLong(revision) + 7)));
        assertEquals(revision, stale.currentRevision());
        assertEquals(0, scalar("SELECT COUNT(*) FROM skill_publish_request"));
        assertThrows(
                PayrollForbiddenException.class,
                () -> store.stagePublish("chk-helper", "描述", body("二版"), false, revision, "", " "),
                "无登录身份不能提交");
    }

    private SkillPublishRequest stage(
            String id, String description, String body, boolean executionEnabled, String operator) {
        return store.stagePublish(
                id,
                description,
                body,
                executionEnabled,
                String.valueOf(row(id).revision()),
                "提交 " + description,
                operator);
    }

    private void stageWithRevision(String id, String body, String revision) {
        store.stagePublish(id, "描述", body, false, revision, "提交", AUTHOR);
    }

    private JdbcSkillStore.Row approve(SkillPublishRequest request, String revision) {
        store.approvePublish(request.requestId(), revision, REVIEWER);
        return row(request.skillId());
    }

    private List<Long> requestIds() {
        return store.publishRequests().stream().map(SkillPublishRequest::requestId).toList();
    }

    /** Gauge 是全局单例；提交/审批都在事务内重算，断言它与本测试库的待审数一致即可。 */
    private double pendingGauge() {
        Gauge gauge = registry.find(SkillMetrics.PUBLISH_PENDING).gauge();
        return gauge == null ? -1D : gauge.value();
    }

    private JdbcSkillStore.Row row(String id) {
        return store.find(id).orElseThrow(() -> new AssertionError("技能行缺失：" + id));
    }

    private long scalar(String sql) {
        try (Connection connection = database.dataSource().getConnection();
                Statement statement = connection.createStatement();
                ResultSet rs = statement.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : -1L;
        } catch (Exception e) {
            throw new AssertionError("直查库失败：" + sql, e);
        }
    }

    private static String body(String marker) {
        return "## 角色\n\n" + marker + "\n\n## 规则\n\n" + RULES.repeat(8);
    }
}
