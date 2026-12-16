package io.agentscope.examples.payroll.db.support;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * docs/mybatis-migration-prd.md §5.0.1 的 57 行事务登记表（55 L2 + 2 L1）。
 *
 * <p>这是唯一权威副本：文档里的表与本文件必须逐条对应。{@code migrated=false} 表示该
 * store 尚未迁到 MyBatis，此时给它加 {@code @Transactional} 是错的——Spring 事务绑定的是
 * Spring 池里的连接，而 store 仍走自建连接。注解必须与该 store 的 Mapper 改造同一提交，
 * 并把对应行的 migrated 改成 true。
 */
public final class TransactionRegistry {

    public enum Level {
        /** 跨 store 级联，只在服务层标注。 */
        L1,
        /** store 方法内多条语句同成败。 */
        L2
    }

    public record Entry(
            String batch, String store, String method, Level level, String note, boolean migrated) {

        public String key() {
            return store + '#' + method;
        }
    }

    private static final String DB = "io.agentscope.examples.payroll.db.";
    private static final String SKILL = "io.agentscope.examples.payroll.skill.";
    private static final String PROMPT = "io.agentscope.examples.payroll.prompt.";
    private static final String KB = "io.agentscope.examples.payroll.kb.";

    public static final List<Entry> ENTRIES =
            List.of(
                    entry("P1", DB + "JdbcChatFeedbackStore", "upsert", Level.L2, "先查存在性 → INSERT / UPDATE", true),
                    entry("P1", DB + "DevTaskStore", "replacePlan", Level.L2, "DELETE 全量 → 批量插入；失败即计划被清空", true),
                    entry("P1", DB + "DevArtifactStore", "save", Level.L2, "nextVersion SELECT → INSERT", true),
                    entry("P2", DB + "JdbcChatTurnStore", "createWithUserMessage", Level.L2, "用户消息 → 轮次 → 会话时间", true),
                    entry("P2", DB + "JdbcChatTurnStore", "nextFencing", Level.L2, "SELECT 最大值 → UPDATE/INSERT 计数器 → 回读", true),
                    entry("P2", DB + "JdbcChatStore", "appendAssistant", Level.L2, "消息 → 提案 / 追溯 / 引用", true),
                    entry("P2", DB + "JdbcChatStore", "appendTraces", Level.L2, "循环 INSERT 追溯", true),
                    entry("P2", DB + "ChatDataService", "delete", Level.L1, "跨会话子表 → 会话；同一事务全成全败", true),
                    entry("P2", DB + "ChatDataService", "clear", Level.L1, "跨会话子表 → 重置上下文；原无事务，语义改为全成全败", true),
                    entry("P2", DB + "ChatAttachmentStore", "bind", Level.L2, "循环条件 UPDATE", true),
                    entry("P2", DB + "JdbcAgentTeamStore", "markPrimary", Level.L2, "SELECT 运行 → 清主标记 → 置主标记", true),
                    entry("P2", DB + "JdbcPayrollRunStore", "createDraft", Level.L2, "批次 → 明细 → 失败行", true),
                    entry("P2", DB + "JdbcPayrollRunStore", "recordEmailResults", Level.L2, "明细批量 UPDATE → email_deliveries 批量 INSERT", true),
                    entry("M9", DB + "JdbcPayrollRunStore", "finalizeResults", Level.L2, "循环更新明细 → 条件置 FINALIZED（CAS 失败整体回滚）", true),
                    entry("P2", DB + "JdbcApprovalStore", "createFlow", Level.L2, "INSERT 链 → 原子替换节点", true),
                    entry("P2", DB + "JdbcApprovalStore", "updateFlow", Level.L2, "UPDATE 链 → 原子替换节点", true),
                    entry("P2", DB + "JdbcApprovalStore", "deleteFlow", Level.L2, "DELETE 节点 → DELETE 链", true),
                    entry("P2", DB + "JdbcAdminRepository", "updateDepartment", Level.L2, "UPDATE 员工部门名 → UPDATE departments", true),
                    entry("P2", DB + "JdbcUserProfileStore", "upsert", Level.L2, "upsert 条目 → 回读", true),
                    entry("P2", DB + "JdbcUserProfileStore", "purge", Level.L2, "DELETE 条目 → DELETE 抽取记录", true),
                    entry("P2", DB + "JdbcUserProfileStore", "complete", Level.L2, "循环 upsert → 置抽取记录 DONE", true),
                    entry("P2", DB + "EmployeeBindingStore", "upsert", Level.L2, "按 revision UPDATE → INSERT 兜底 → 回读", true),
                    entry("P2", DB + "EmployeeBindingStore", "revoke", Level.L2, "按 revision 置 REVOKED → 回读", true),
                    entry("P2", DB + "JdbcAgentDefinitionRepository", "save", Level.L2, "lockRevisions → INSERT / UPDATE", true),
                    entry("P2", DB + "JdbcAgentDefinitionRepository", "delete", Level.L2, "lockRevisions → DELETE", true),
                    entry("P2", DB + "JdbcAgentDefinitionRepository", "rollback", Level.L2, "lockRevisions → 恢复版本内容", true),
                    entry("P2", DB + "JdbcAgentDefinitionRepository", "importIfEmpty", Level.L2, "lockRevisions → 循环 INSERT", true),
                    entry("P2", PROMPT + "JdbcPromptOverrideStore", "save", Level.L2, "lockRevisions → INSERT / UPDATE", true),
                    entry("P2", PROMPT + "JdbcPromptOverrideStore", "rollback", Level.L2, "lockRevisions → 恢复版本内容", true),
                    entry("P2", PROMPT + "JdbcPromptOverrideStore", "clear", Level.L2, "lockRevisions → DELETE", true),
                    entry("M5", SKILL + "SkillWriteDao", "write", Level.L2, "锁定义行 → 版本/清单/blob 指针 → 定义派生列", true),
                    entry("M5", SKILL + "SkillWriteDao", "replaceFiles", Level.L2, "锁行 → 重建清单与 blob 指针", true),
                    entry("M5", SKILL + "SkillWriteDao", "deleteFile", Level.L2, "锁行 → 删清单行 → 刷新定义", true),
                    entry("M5", SKILL + "SkillWriteDao", "writeFile", Level.L2, "锁行 → 删旧行 → 写新行 → 刷新定义", true),
                    entry("M5", SKILL + "SkillWriteDao", "delete", Level.L2, "删清单 → 删版本 → 删定义", true),
                    entry("M5", SKILL + "SkillWriteDao", "rollback", Level.L2, "锁行 → 追加版本 → 重建清单", true),
                    entry("M5", SKILL + "SkillWriteDao", "stagePublish", Level.L2, "锁行 → 追加版本 → upsert 待审行", true),
                    entry("M5", SKILL + "SkillWriteDao", "approvePublish", Level.L2, "前移指针 → 派生列 → 终态标记", true),
                    entry("M5", SKILL + "SkillWriteDao", "rejectPublish", Level.L2, "锁待审行 → 终态标记", true),
                    entry("M5", SKILL + "SkillWriteDao", "withdrawPublish", Level.L2, "锁待审行 → 终态标记", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "ingestSucceeded", Level.L2, "文档结果与 READY → 任务成功 → 登记 UPSERT", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "ingestFailed", Level.L2, "删分块 → 文档 FAILED → 任务失败 → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "ingestCanceled", Level.L2, "删分块 → 文档 PENDING → 任务取消 → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "queueIngest", Level.L2, "任务入库 → 文档 PENDING → 停用旧分块 → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "cancelTask", Level.L2, "请求取消 → 队列中直接终态 → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "failQueuedTask", Level.L2, "任务失败 → 删分块 → 文档 FAILED → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "recoverCancelAndCleanup", Level.L2, "任务取消 → 删分块 → 文档 PENDING → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "recoverRequeue", Level.L2, "文档 PENDING → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "recoverRetry", Level.L2, "旧任务失败 → 删分块 → 新任务 → 文档 PENDING → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "recoverExhausted", Level.L2, "任务失败 → 删分块 → 文档 FAILED → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "deleteDocumentState", Level.L2, "取消任务 → 软删文档 → 删分块与标签 → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "disableDocument", Level.L2, "分块 INACTIVE → 文档 DISABLED → 登记 DELETE", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "enableDocument", Level.L2, "分块 ACTIVE → 文档 READY → 登记 UPSERT", true),
                    entry("ES-B2", KB + "KbIndexStateTx", "deleteSeriesState", Level.L2, "级联删除全系列 → 清文档同步行 → 登记系列 DELETE → 软删系列", true),
                    entry("A2", KB + "KbFaqWriteService", "create", Level.L2, "插入 FAQ → 批量插入词条（唯一键冲突整体回滚）", true),
                    entry("A2", KB + "KbFaqWriteService", "update", Level.L2, "CAS 更新 FAQ → 删旧词条 → 插入新词条", true),
                    entry("A2", KB + "KbFaqWriteService", "delete", Level.L2, "删除词条 → CAS 删除 FAQ", true));

    private TransactionRegistry() {
    }

    /** 已迁到 MyBatis、允许（且必须）携带 @Transactional 的方法。 */
    public static Set<String> migratedKeys() {
        return ENTRIES.stream()
                .filter(Entry::migrated)
                .map(Entry::key)
                .collect(Collectors.toUnmodifiableSet());
    }

    public static Set<String> allKeys() {
        return ENTRIES.stream().map(Entry::key).collect(Collectors.toUnmodifiableSet());
    }

    private static Entry entry(String batch, String store, String method, Level level, String note) {
        return new Entry(batch, store, method, level, note, false);
    }

    private static Entry entry(
            String batch, String store, String method, Level level, String note, boolean migrated) {
        return new Entry(batch, store, method, level, note, migrated);
    }
}