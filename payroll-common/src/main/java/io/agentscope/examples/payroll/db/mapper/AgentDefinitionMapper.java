package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/**
 * 智能体定义与版本历史：写路径先 {@code SELECT ... FOR UPDATE} 锁全表再重算目录指纹，
 * 并发插入由主键兜底。
 */
public interface AgentDefinitionMapper {

    record DefinitionRow(String id, String payloadJson, long revision) {}

    record RevisionRow(String id, long revision) {}

    record VersionRow(
            int versionNo,
            String changeNote,
            String createdBy,
            LocalDateTime createdAt) {}

    record VersionInsert(
            String agentId,
            int versionNo,
            String payloadJson,
            String changeNote,
            String createdBy,
            LocalDateTime createdAt) {}

    List<DefinitionRow> loadAll();

    DefinitionRow find(@Param("id") String id);

    /** 锁住全部定义行后返回行级 revision；空表依赖唯一键兜底并发的首次插入。 */
    List<RevisionRow> lockAll();

    int insert(
            @Param("id") String id,
            @Param("payloadJson") String payloadJson,
            @Param("revision") long revision,
            @Param("operator") String operator,
            @Param("updatedAt") LocalDateTime updatedAt);

    int update(
            @Param("id") String id,
            @Param("payloadJson") String payloadJson,
            @Param("revision") long revision,
            @Param("operator") String operator,
            @Param("updatedAt") LocalDateTime updatedAt);

    int deleteDefinition(@Param("id") String id);

    int deleteVersions(@Param("agentId") String agentId);

    int nextVersionNo(@Param("agentId") String agentId);

    int insertVersion(VersionInsert row);

    List<VersionRow> versions(@Param("agentId") String agentId);

    String versionPayload(
            @Param("agentId") String agentId, @Param("versionNo") int versionNo);
}
