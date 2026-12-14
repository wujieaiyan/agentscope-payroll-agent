package io.agentscope.examples.payroll.db;

import io.agentscope.examples.payroll.db.mapper.EmployeeBindingMapper;
import io.agentscope.examples.payroll.db.mapper.EmployeeBindingMapper.BindingRow;
import io.agentscope.examples.payroll.db.mapper.EmployeeBindingMapper.ViewRow;
import io.agentscope.examples.payroll.domain.PayrollConflictException;
import io.agentscope.examples.payroll.domain.PayrollNotFoundException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 账号与员工档案的显式绑定；一账号一条、一员工一个账号，写路径按 revision 做乐观并发。 */
public class EmployeeBindingStore {

    private final EmployeeBindingMapper mapper;

    public EmployeeBindingStore(EmployeeBindingMapper mapper) {
        this.mapper = mapper;
    }

    public record Binding(
            long userId,
            String employeeId,
            String source,
            long revision,
            Long boundBy,
            LocalDateTime boundAt,
            LocalDateTime updatedAt) {}

    public record BindingView(
            long userId,
            String username,
            String displayName,
            String employeeId,
            String employeeName,
            String employeeDepartment,
            long revision,
            String bindingStatus,
            boolean active) {}

    public Optional<Binding> find(long userId) {
        try {
            return Optional.ofNullable(mapper.find(userId)).map(EmployeeBindingStore::toBinding);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询身份绑定失败：" + e.getMessage(), e);
        }
    }

    /** 单账号的完整视图（账号 + 员工姓名/部门），用于组装身份快照。 */
    public Optional<BindingView> view(long userId) {
        try {
            return Optional.ofNullable(mapper.view(userId)).map(EmployeeBindingStore::toView);
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询身份绑定失败：" + e.getMessage(), e);
        }
    }

    /** 管理台列表：账号为主，左连绑定与员工档案；query 同时匹配账号、显示名、工号与员工姓名。 */
    public List<BindingView> search(String query) {
        String keyword = query == null ? "" : query.trim();
        String pattern = keyword.isEmpty() ? null : "%" + keyword.toLowerCase() + "%";
        try {
            return mapper.search(pattern).stream().map(EmployeeBindingStore::toView).toList();
        } catch (DataAccessException e) {
            throw new IllegalStateException("查询身份绑定失败：" + e.getMessage(), e);
        }
    }

    /**
     * 建立或变更绑定：员工必须存在且未被其它账号占用；revision 为 null 表示新建或管理员已知当前值。
     *
     * @return 写入后的绑定
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Binding upsert(long actorUserId, long userId, String employeeId, Long expectedRevision) {
        String normalized = requireText(employeeId, "工号").toUpperCase();
        requireUser(userId);
        requireEmployee(normalized);
        BindingRow existing = mapper.find(userId);
        if (existing == null) {
            Long owner = mapper.ownerOf(normalized);
            if (owner != null) {
                throw conflict("该员工已被账号 " + owner + " 绑定", "0");
            }
            mapper.insert(userId, normalized, actorUserId);
            return findAfterWrite(userId);
        }
        if (expectedRevision != null && expectedRevision != existing.revision()) {
            throw conflict("绑定已被其他管理员修改，请刷新后重试", Long.toString(existing.revision()));
        }
        Long owner = mapper.ownerOf(normalized);
        if (owner != null && owner != userId) {
            throw conflict("该员工已被账号 " + owner + " 绑定", Long.toString(existing.revision()));
        }
        int updated =
                mapper.update(
                        userId,
                        normalized,
                        actorUserId,
                        existing.revision(),
                        existing.revision() + 1);
        if (updated == 0) {
            throw conflict("绑定已被其他管理员修改，请刷新后重试", Long.toString(existing.revision()));
        }
        return findAfterWrite(userId);
    }

    /** 解除绑定；不存在时返回空，revision 不匹配返回 409。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Optional<Binding> revoke(long userId, Long expectedRevision) {
        BindingRow existing = mapper.find(userId);
        if (existing == null) {
            return Optional.empty();
        }
        if (expectedRevision != null && expectedRevision != existing.revision()) {
            throw conflict("绑定已被其他管理员修改，请刷新后重试", Long.toString(existing.revision()));
        }
        mapper.delete(userId);
        return Optional.of(toBinding(existing));
    }

    private Binding findAfterWrite(long userId) {
        BindingRow row = mapper.find(userId);
        if (row == null) {
            throw new IllegalStateException("绑定写入后读取失败");
        }
        return toBinding(row);
    }

    private void requireUser(long userId) {
        if (mapper.userExists(userId) == null) {
            throw new PayrollNotFoundException("账号不存在：" + userId);
        }
    }

    private void requireEmployee(String employeeId) {
        if (mapper.employeeActive(employeeId) == null) {
            throw conflict("员工不存在或已停用：" + employeeId, null);
        }
    }

    private static Binding toBinding(BindingRow row) {
        return new Binding(
                row.userId(),
                row.employeeId(),
                row.source(),
                row.revision(),
                row.boundBy(),
                row.boundAt(),
                row.updatedAt());
    }

    private static BindingView toView(ViewRow row) {
        String employeeId = row.employeeId();
        boolean bound = employeeId != null && !employeeId.isBlank();
        long revision = row.revision() == null ? 0L : row.revision();
        return new BindingView(
                row.userId(),
                row.username(),
                row.displayName(),
                bound ? employeeId : "",
                bound ? row.employeeName() : "",
                bound ? row.employeeDepartment() : "",
                bound ? revision : 0L,
                bound ? "ACTIVE" : "NONE",
                row.active());
    }

    private static String requireText(String value, String label) {
        String text = value == null ? "" : value.trim();
        if (text.isEmpty()) {
            throw new PayrollConflictException("请填写" + label);
        }
        if (text.length() > 32) {
            throw new PayrollConflictException(label + "长度不能超过 32");
        }
        return text;
    }

    private static PayrollConflictException conflict(String message, String currentRevision) {
        return new PayrollConflictException(message, currentRevision);
    }
}
