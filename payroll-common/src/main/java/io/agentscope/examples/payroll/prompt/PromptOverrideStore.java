package io.agentscope.examples.payroll.prompt;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 提示词覆盖存储端口（规格 G2）。管理台写入与运行期刷新读同一份数据。
 *
 * <p>回滚只前移 {@code current_version_id}，版本行只追加不修改，与技能版本模型同构。
 */
public interface PromptOverrideStore {

    /** 覆盖定义；{@code currentVersionNo} 为 0 表示尚未挂版本（正常路径不会出现）。 */
    record Definition(
            String key,
            String baselinePath,
            String baselineHash,
            Long currentVersionId,
            int currentVersionNo,
            long revision,
            String createdBy,
            LocalDateTime createdAt,
            String updatedBy,
            LocalDateTime updatedAt) {}

    record Version(
            int versionNo,
            long versionId,
            String bodyMd,
            String contentHash,
            int contentLength,
            String changeNote,
            String createdBy,
            LocalDateTime createdAt,
            boolean current) {}

    List<Definition> definitions();

    Optional<Definition> definition(String key);

    /** 版本时间线，按版本号倒序；{@code current} 标记当前指针。 */
    List<Version> versions(String key);

    /** 当前生效的覆盖正文；没有定义或指针为空时为空。 */
    Optional<String> currentBody(String key);

    /**
     * 保存一版覆盖：首次写定义 + v1，之后追加版本并前移指针。
     *
     * @param expectedRevision 乐观并发令牌；空白表示不校验
     */
    Definition save(
            String key,
            String baselinePath,
            String baselineHash,
            String bodyMd,
            String changeNote,
            String actor,
            String expectedRevision);

    Definition rollback(String key, int versionNo, String actor, String expectedRevision);

    /** 清除覆盖：删版本行与定义行；不存在返回 false。 */
    boolean clear(String key, String expectedRevision);

    /** 目录指纹（{@code key:current_version_id} 的哈希）；运行期据此判断是否需要重建快照。 */
    String fingerprint();
}
