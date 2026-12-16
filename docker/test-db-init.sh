#!/bin/sh
# 只在容器首次初始化（tmpfs 空目录）时由 mysql 镜像入口执行：建测试账号。
#
# 账号只拿到测试 schema 的权限：
#   - payroll_test：compose 里 MYSQL_DATABASE 建的默认库（DdlSyntaxTest 直接用它）；
#   - payroll\_t\_%：MySqlTestDatabase 每个测试类临时建的独立 schema。
# root 密码由 compose 注入（仅测试默认值），脚本里通过 MYSQL_PWD 传递，不上命令行。

set -e

MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot <<SQL
CREATE USER IF NOT EXISTS '${PAYROLL_TEST_MYSQL_USER}'@'%' IDENTIFIED BY '${PAYROLL_TEST_MYSQL_PASSWORD}';
ALTER USER '${PAYROLL_TEST_MYSQL_USER}'@'%' IDENTIFIED BY '${PAYROLL_TEST_MYSQL_PASSWORD}';
GRANT ALL PRIVILEGES ON \`payroll_test\`.* TO '${PAYROLL_TEST_MYSQL_USER}'@'%';
GRANT ALL PRIVILEGES ON \`payroll\_t\_%\`.* TO '${PAYROLL_TEST_MYSQL_USER}'@'%';
FLUSH PRIVILEGES;
SQL
