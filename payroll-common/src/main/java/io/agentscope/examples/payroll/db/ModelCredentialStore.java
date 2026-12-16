package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.ModelCredentialMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

/** 页面录入密钥的密文存储；连接元数据仍留在 Nacos。 */
public final class ModelCredentialStore {

    public record Credential(
            String connectionId,
            String ciphertext,
            String nonce,
            int keyVersion,
            String createdBy,
            LocalDateTime createdAt,
            LocalDateTime updatedAt,
            LocalDateTime lastUsedAt) {}

    private final ModelCredentialMapper mapper;

    public ModelCredentialStore(ModelCredentialMapper mapper) {
        this.mapper = mapper;
    }

    public Optional<Credential> find(String connectionId) {
        return Optional.ofNullable(mapper.find(connectionId));
    }

    /** 幂等写入：同连接已有记录时替换密文，保留 createdAt。 */
    public Credential upsert(
            String connectionId,
            String ciphertext,
            String nonce,
            int keyVersion,
            String operator) {
        mapper.upsert(
                id(connectionId),
                connectionId,
                ciphertext,
                nonce,
                keyVersion,
                operator,
                LocalDateTime.now());
        return find(connectionId).orElseThrow();
    }

    public boolean delete(String connectionId) {
        return mapper.delete(connectionId) > 0;
    }

    public void touchUsed(String connectionId) {
        mapper.touchUsed(connectionId, LocalDateTime.now());
    }

    public List<String> listConnectionIds() {
        return mapper.listConnectionIds();
    }

    private static String id(String connectionId) {
        String value = "cred-" + connectionId;
        return value.length() <= 64 ? value : value.substring(0, 64);
    }
}
