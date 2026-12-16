#!/usr/bin/env bash
# 数据库访问守卫：把「Java 里写 SQL / 出现第二个池 / 出现 H2 / 绕过连接入口」变成可见失败。
#
# A/C/D 与 scripts/db-guard-allowlist.txt 比较，只许降不许升；
# B（DriverManager 与第二个 Hikari 池）是硬零规则，不参与白名单。
#
# 用法：
#   bash scripts/check-db-guards.sh            # 校验
#   bash scripts/check-db-guards.sh --print    # 只打印当前值
#   bash scripts/check-db-guards.sh --update   # 把当前值写入白名单（只允许在批次收尾时用）
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ALLOWLIST="$ROOT/scripts/db-guard-allowlist.txt"
cd "$ROOT"

MODE="check"
case "${1:-}" in
    --print) MODE="print" ;;
    --update) MODE="update" ;;
    "") ;;
    *)
        echo "用法：$0 [--print|--update]" >&2
        exit 2
        ;;
esac

sql_files=$(grep -rlE '"(SELECT|INSERT|UPDATE|DELETE|MERGE)[[:space:]*]' --include=*.java */src/main/java | wc -l | tr -d ' ' || true)
sql_statements=$(grep -rhE '"(SELECT|INSERT|UPDATE|DELETE|MERGE)[[:space:]*]' --include=*.java */src/main/java | wc -l | tr -d ' ' || true)
h2_files=$(grep -rl "jdbc:h2:" --include=*.java --include=*.yml */src | wc -l | tr -d ' ' || true)
h2_occurrences=$(grep -rh "jdbc:h2:" --include=*.java --include=*.yml */src | wc -l | tr -d ' ' || true)
connection_files=$(grep -rl "database\.connection()" --include=*.java */src/main/java | wc -l | tr -d ' ' || true)
connection_calls=$(grep -rho "database\.connection()" --include=*.java */src/main/java | wc -l | tr -d ' ' || true)

echo "A. 主源码内联 SQL      : ${sql_files} 文件 / ${sql_statements} 条"
echo "C. 源码 H2 URL（含测试） : ${h2_files} 文件 / ${h2_occurrences} 处"
echo "D. database.connection : ${connection_files} 文件 / ${connection_calls} 次"

if [ "$MODE" = "print" ]; then
    exit 0
fi

if [ "$MODE" = "update" ]; then
    {
        echo "# 数据库访问守卫允许上限（只许降，不许升）。"
        echo "# 每次迁移批次合入后，用 bash scripts/check-db-guards.sh --update 下调到实测值；"
        echo "# M5 结束时 A/D 必须为 0，M7 结束时 C 必须为 0。"
        echo "#"
        echo "# A. 主源码 Java 内联 SQL（\"SELECT / \"INSERT / \"UPDATE / \"DELETE / \"MERGE，后接空白或 *）"
        echo "sql_files=${sql_files}"
        echo "sql_statements=${sql_statements}"
        echo "# C. 源码（main 与 test）H2 URL（java/yml）"
        echo "h2_files=${h2_files}"
        echo "h2_occurrences=${h2_occurrences}"
        echo "# D. 主源码 database.connection() 调用"
        echo "connection_files=${connection_files}"
        echo "connection_calls=${connection_calls}"
    } > "$ALLOWLIST"
    echo "已更新白名单：$ALLOWLIST"
    exit 0
fi

if [ ! -f "$ALLOWLIST" ]; then
    echo "缺少白名单：$ALLOWLIST" >&2
    exit 2
fi

allowed() {
    sed -n "s/^$1=//p" "$ALLOWLIST" | tail -1
}

failed=0
compare() {
    local name="$1" current="$2" file="$3" key="$4"
    local limit
    limit="$(allowed "$key")"
    if [ -z "$limit" ]; then
        echo "白名单缺少键：$key" >&2
        failed=1
        return
    fi
    if [ "$current" -gt "$limit" ]; then
        echo "✗ ${name} 增加：${limit} → ${current}（${file}）" >&2
        failed=1
    elif [ "$current" -lt "$limit" ]; then
        echo "· ${name} 已下降：${limit} → ${current}（可执行 --update 收紧白名单）"
    else
        echo "✓ ${name}：${current}"
    fi
}

compare "A 内联 SQL 文件数" "$sql_files" "$ALLOWLIST" "sql_files"
compare "A 内联 SQL 语句数" "$sql_statements" "$ALLOWLIST" "sql_statements"
compare "C H2 URL 文件数" "$h2_files" "$ALLOWLIST" "h2_files"
compare "C H2 URL 处数" "$h2_occurrences" "$ALLOWLIST" "h2_occurrences"
compare "D 连接调用文件数" "$connection_files" "$ALLOWLIST" "connection_files"
compare "D 连接调用次数" "$connection_calls" "$ALLOWLIST" "connection_calls"

# B. DriverManager 为硬零规则：所有连接必须经由 Hikari 池。
driver_manager=$(grep -rn "java\.sql\.DriverManager\|DriverManager\.getConnection" --include=*.java */src/main/java || true)
if [ -n "$driver_manager" ]; then
    echo "✗ B DriverManager 出现在主源码：" >&2
    echo "$driver_manager" >&2
    failed=1
else
    echo "✓ B 主源码无 DriverManager"
fi

# B. 连接池只允许 DataSourceConfiguration 创建。
hikari_new=$(grep -rnE "new Hikari(DataSource|Config)" --include=*.java */src/main/java \
    | grep -v "/payroll/db/" \
    | grep -v "/payroll/config/DataSourceConfiguration.java" || true)
if [ -n "$hikari_new" ]; then
    echo "✗ B 第二个 Hikari 池出现在 DataSourceConfiguration 与 db 包之外：" >&2
    echo "$hikari_new" >&2
    failed=1
else
    echo "✓ B Hikari 池只由 DataSourceConfiguration 创建"
fi

if [ "$failed" -ne 0 ]; then
    echo "数据库守卫未通过。" >&2
    exit 1
fi
echo "数据库守卫通过。"
