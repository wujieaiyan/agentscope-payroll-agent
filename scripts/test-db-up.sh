#!/usr/bin/env bash
# 启动 payroll-tests 专用的一次性 MySQL 8，并输出连接方式。
#
# 与生产演练用的 docker/docker-compose.yml 分开：这里不挂持久卷、只绑 127.0.0.1，
# 容器删掉数据就没了，不会污染本地 data/ 或部门的 MySQL。
#
# 用法：
#   ./scripts/test-db-up.sh                 # 启动并等到 healthy，打印导出段
#   eval "$(./scripts/test-db-up.sh --env)" # 只导出 PAYROLL_TEST_MYSQL_*
#   ./scripts/test-db-down.sh               # 停止并删除容器
#
# 账号只用于这份测试容器：默认 payroll_test/payroll_test，可在
# PAYROLL_TEST_MYSQL_USER/_PASSWORD 覆盖；root 是镜像生成的随机密码，不在这里出现。
# 任何非测试用途都不要复用这份 compose。

set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
COMPOSE_FILE="docker/docker-compose.test.yml"
PROJECT_NAME="payroll-test"
PORT=${PAYROLL_TEST_MYSQL_PORT:-13307}
DATABASE="payroll_test"
USER_NAME=${PAYROLL_TEST_MYSQL_USER:-payroll_test}
USER_PASSWORD=${PAYROLL_TEST_MYSQL_PASSWORD:-payroll_test}

if command -v docker >/dev/null 2>&1; then
    compose() { (cd "$ROOT_DIR" && docker compose -p "$PROJECT_NAME" -f "$COMPOSE_FILE" "$@"); }
elif command -v wsl.exe >/dev/null 2>&1; then
    # Windows 侧没有 docker.exe 时走 WSL：compose 文件在 /mnt/d/... 下执行。
    WIN_DIR=$(cd "$ROOT_DIR" && pwd -W)
    WSL_DIR=$(wsl.exe wslpath -u "$WIN_DIR" | tr -d '\r')
    compose() {
        WSL_UTF8=1 wsl.exe -e sh -lc \
            "cd '$WSL_DIR' && docker compose -p '$PROJECT_NAME' -f '$COMPOSE_FILE' $(printf '%q ' "$@")"
    }
else
    echo "未找到 docker，也没有 wsl.exe；请先启动 Docker Desktop 或在 WSL 内安装 docker。" >&2
    exit 1
fi

JDBC_URL="jdbc:mysql://127.0.0.1:${PORT}/${DATABASE}?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true&rewriteBatchedStatements=true"

emit_env() {
    printf "export PAYROLL_TEST_MYSQL_JDBC='%s'\n" "$JDBC_URL"
    printf "export PAYROLL_TEST_MYSQL_USER='%s'\n" "$USER_NAME"
    printf "export PAYROLL_TEST_MYSQL_PASSWORD='%s'\n" "$USER_PASSWORD"
}

if [ "${1:-}" = "--env" ]; then
    emit_env
    exit 0
fi

compose up -d --wait --wait-timeout 180

echo "MySQL 测试库已就绪：127.0.0.1:${PORT}/${DATABASE}（容器 payroll-test-mysql）"
echo "测试账号：${USER_NAME}（仅授权 payroll_test 与 payroll_t_% 两类 schema）"
echo
emit_env
echo
echo "示例："
echo "  eval \"\$(./scripts/test-db-up.sh --env)\""
echo "  mvn -o -pl payroll-tests -am test -Dtest=DdlSyntaxTest -Dsurefire.failIfNoSpecifiedTests=false"
