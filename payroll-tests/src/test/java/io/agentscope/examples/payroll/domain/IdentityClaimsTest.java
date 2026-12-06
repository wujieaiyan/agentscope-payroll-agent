package io.agentscope.examples.payroll.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class IdentityClaimsTest {

    private static final AuthUser USER =
            new AuthUser(7L, "zhangwei", "张伟", "EMPLOYEE", "员工", 3L, "研发部", Set.of());

    @Test
    @DisplayName("version 计算稳定且与字段顺序一致")
    void versionIsStable() {
        String first =
                IdentitySnapshot.computeVersion(
                        7L, "zhangwei", "张伟", "EMPLOYEE", "员工", 3L, "", "", "", "NONE", 0L);
        String second =
                IdentitySnapshot.computeVersion(
                        7L, "zhangwei", "张伟", "EMPLOYEE", "员工", 3L, "", "", "", "NONE", 0L);

        assertEquals(first, second);
        assertEquals(16, first.length());
        assertTrue(first.matches("[0-9a-f]{16}"));
    }

    @Test
    @DisplayName("空串与 null 归一后 version 一致")
    void versionNormalizesNullAndBlank() {
        String withNull =
                IdentitySnapshot.computeVersion(
                        7L, null, null, null, null, null, null, null, null, null, 0L);
        String withBlank =
                IdentitySnapshot.computeVersion(7L, "", "", "", "", null, "", "", "", "", 0L);

        assertEquals(withBlank, withNull);
    }

    @Test
    @DisplayName("未绑定员工时快照为 NONE 且不带工号")
    void unboundSnapshotHasNoEmployee() {
        IdentitySnapshot snapshot = IdentitySnapshot.of(USER, "", "", "", 0L);

        assertEquals(IdentitySnapshot.BINDING_NONE, snapshot.bindingStatus());
        assertEquals("", snapshot.employeeId());
        assertFalse(snapshot.bound());
        assertTrue(snapshot.versionMatches());
    }

    @Test
    @DisplayName("已绑定员工时快照为 ACTIVE 且 revision 至少为 1")
    void boundSnapshotCarriesEmployee() {
        IdentitySnapshot snapshot = IdentitySnapshot.of(USER, "EMP007", "武杰", "薪酬部", 2L);

        assertEquals(IdentitySnapshot.BINDING_ACTIVE, snapshot.bindingStatus());
        assertEquals("EMP007", snapshot.employeeId());
        assertEquals("武杰", snapshot.employeeName());
        assertEquals(2L, snapshot.bindingRevision());
        assertTrue(snapshot.bound());
        assertTrue(snapshot.versionMatches());
    }

    @Test
    @DisplayName("version 被篡改或缺省时校验失败")
    void tamperedVersionIsRejected() {
        IdentitySnapshot valid = IdentitySnapshot.of(USER, "EMP007", "武杰", "薪酬部", 2L);
        IdentitySnapshot tampered =
                new IdentitySnapshot(
                        valid.userId(),
                        valid.username(),
                        valid.displayName(),
                        valid.roleCode(),
                        valid.roleName(),
                        valid.departmentId(),
                        valid.employeeId(),
                        valid.employeeName(),
                        valid.employeeDepartment(),
                        valid.bindingStatus(),
                        valid.bindingRevision(),
                        "0000000000000000");
        IdentitySnapshot missing =
                new IdentitySnapshot(
                        valid.userId(),
                        valid.username(),
                        valid.displayName(),
                        valid.roleCode(),
                        valid.roleName(),
                        valid.departmentId(),
                        valid.employeeId(),
                        valid.employeeName(),
                        valid.employeeDepartment(),
                        valid.bindingStatus(),
                        valid.bindingRevision(),
                        "");

        assertFalse(tampered.versionMatches());
        assertFalse(missing.versionMatches());
    }

    @Test
    @DisplayName("快照只含身份字段，不含口令、权限明细与薪资")
    void snapshotExposesOnlyIdentityFields() {
        List<String> components =
                Arrays.stream(IdentitySnapshot.class.getRecordComponents())
                        .map(java.lang.reflect.RecordComponent::getName)
                        .toList();

        assertEquals(
                List.of(
                        "userId",
                        "username",
                        "displayName",
                        "roleCode",
                        "roleName",
                        "departmentId",
                        "employeeId",
                        "employeeName",
                        "employeeDepartment",
                        "bindingStatus",
                        "bindingRevision",
                        "version"),
                components);
    }
}
