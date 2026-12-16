#!/usr/bin/env bash
# 停止并删除测试 MySQL（docker/docker-compose.test.yml）。
#
# 容器数据在 tmpfs 上，down 之后不会留下任何测试库数据；
# 生产演练用的 docker/docker-compose.yml 不受影响。

set -euo pipefail

ROOT_DIR=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
COMPOSE_FILE="docker/docker-compose.test.yml"
PROJECT_NAME="payroll-test"

if command -v docker >/dev/null 2>&1; then
    compose() { (cd "$ROOT_DIR" && docker compose -p "$PROJECT_NAME" -f "$COMPOSE_FILE" "$@"); }
elif command -v wsl.exe >/dev/null 2>&1; then
    WIN_DIR=$(cd "$ROOT_DIR" && pwd -W)
    WSL_DIR=$(wsl.exe wslpath -u "$WIN_DIR" | tr -d '\r')
    compose() {
        WSL_UTF8=1 wsl.exe -e sh -lc \
            "cd '$WSL_DIR' && docker compose -p '$PROJECT_NAME' -f '$COMPOSE_FILE' $(printf '%q ' "$@")"
    }
else
    echo "未找到 docker，也没有 wsl.exe。" >&2
    exit 1
fi

compose down -v --remove-orphans
echo "测试 MySQL 已删除（payroll-test）。"
