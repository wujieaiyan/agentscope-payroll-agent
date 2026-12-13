package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** {@code dev_artifacts} 的单语句读写；版本号由 {@code nextVersion} 在同一事务里现算。 */
public interface DevArtifactMapper {

    record ArtifactRow(
            long artifactId,
            String taskId,
            String artifactType,
            int version,
            String owner,
            String title,
            String content,
            String contentHash,
            String diffHash,
            long sizeBytes,
            LocalDateTime createdAt) {}

    int insert(DevArtifactInsert insert);

    List<ArtifactRow> list(@Param("taskId") String taskId);

    List<ArtifactRow> history(@Param("taskId") String taskId, @Param("artifactType") String artifactType);

    ArtifactRow latest(@Param("taskId") String taskId, @Param("artifactType") String artifactType);

    ArtifactRow find(
            @Param("taskId") String taskId,
            @Param("artifactType") String artifactType,
            @Param("version") int version);

    int nextVersion(@Param("taskId") String taskId, @Param("artifactType") String artifactType);
}
