package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;

/**
 * {@code dev_artifacts} 的插入参数载体：record 不可变，自增主键 {@code artifactId} 回填到这里。
 */
public final class DevArtifactInsert {

    private final String taskId;
    private final String artifactType;
    private final int version;
    private final String owner;
    private final String title;
    private final String content;
    private final String contentHash;
    private final String diffHash;
    private final long sizeBytes;
    private final LocalDateTime createdAt;
    private long artifactId;

    public DevArtifactInsert(
            String taskId,
            String artifactType,
            int version,
            String owner,
            String title,
            String content,
            String contentHash,
            String diffHash,
            long sizeBytes,
            LocalDateTime createdAt) {
        this.taskId = taskId;
        this.artifactType = artifactType;
        this.version = version;
        this.owner = owner;
        this.title = title;
        this.content = content;
        this.contentHash = contentHash;
        this.diffHash = diffHash;
        this.sizeBytes = sizeBytes;
        this.createdAt = createdAt;
    }

    public String getTaskId() {
        return taskId;
    }

    public String getArtifactType() {
        return artifactType;
    }

    public int getVersion() {
        return version;
    }

    public String getOwner() {
        return owner;
    }

    public String getTitle() {
        return title;
    }

    public String getContent() {
        return content;
    }

    public String getContentHash() {
        return contentHash;
    }

    public String getDiffHash() {
        return diffHash;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public long getArtifactId() {
        return artifactId;
    }

    public void setArtifactId(long artifactId) {
        this.artifactId = artifactId;
    }
}
