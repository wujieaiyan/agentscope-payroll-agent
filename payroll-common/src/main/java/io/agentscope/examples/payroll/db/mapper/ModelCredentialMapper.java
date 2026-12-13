package io.agentscope.examples.payroll.db.mapper;

import io.agentscope.examples.payroll.db.ModelCredentialStore.Credential;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 模型密钥密文的单语句读写；同连接重复写入由 {@code ON DUPLICATE KEY UPDATE} 收敛。 */
public interface ModelCredentialMapper {

    Credential find(@Param("connectionId") String connectionId);

    int upsert(
            @Param("credentialId") String credentialId,
            @Param("connectionId") String connectionId,
            @Param("ciphertext") String ciphertext,
            @Param("nonce") String nonce,
            @Param("keyVersion") int keyVersion,
            @Param("operator") String operator,
            @Param("now") LocalDateTime now);

    int delete(@Param("connectionId") String connectionId);

    int touchUsed(@Param("connectionId") String connectionId, @Param("now") LocalDateTime now);

    List<String> listConnectionIds();
}
