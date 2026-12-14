package io.agentscope.examples.payroll.db.mapper;

import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Param;

/** 账号-员工绑定的读写；{@code revision} 列的乐观并发校验留在 UPDATE 的 WHERE 里。 */
public interface EmployeeBindingMapper {

    record BindingRow(
            long userId,
            String employeeId,
            String source,
            long revision,
            Long boundBy,
            LocalDateTime boundAt,
            LocalDateTime updatedAt) {}

    /** LEFT JOIN 的列可能全为 NULL；{@code revision} 用包装类型承接。 */
    record ViewRow(
            long userId,
            String username,
            String displayName,
            Long revision,
            String employeeId,
            String employeeName,
            String employeeDepartment,
            boolean active) {}

    BindingRow find(@Param("userId") long userId);

    ViewRow view(@Param("userId") long userId);

    /** {@code pattern} 为 null 时不做过滤，保持原列表语义。 */
    List<ViewRow> search(@Param("pattern") String pattern);

    Integer userExists(@Param("userId") long userId);

    Integer employeeActive(@Param("employeeId") String employeeId);

    Long ownerOf(@Param("employeeId") String employeeId);

    int insert(
            @Param("userId") long userId,
            @Param("employeeId") String employeeId,
            @Param("actorUserId") long actorUserId);

    int update(
            @Param("userId") long userId,
            @Param("employeeId") String employeeId,
            @Param("actorUserId") long actorUserId,
            @Param("revision") long revision,
            @Param("nextRevision") long nextRevision);

    int delete(@Param("userId") long userId);
}
