-- 账号与员工档案的显式绑定：一账号至多一条、一员工至多绑定一个账号。
-- 解除绑定删除行，历史由审计表保留；revision 用于管理台乐观并发。
CREATE TABLE account_employee_binding (
    user_id BIGINT NOT NULL PRIMARY KEY,
    employee_id VARCHAR(32) NOT NULL,
    source VARCHAR(16) NOT NULL DEFAULT 'MANUAL',
    revision BIGINT NOT NULL DEFAULT 1,
    bound_by BIGINT NULL,
    bound_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT uk_binding_employee UNIQUE (employee_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE INDEX idx_binding_employee ON account_employee_binding (employee_id);
