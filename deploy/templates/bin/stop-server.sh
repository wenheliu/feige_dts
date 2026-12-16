#!/bin/sh
# ------------------------------------------------------------
# 飞鸽数据迁移平台（Feige DTS）停止脚本
# 用法: ./stop-server.sh [超时秒数，默认 30]
# ------------------------------------------------------------
set -e

BASE_DIR=$(cd "$(dirname "$0")/.." && pwd)
APP_NAME="feige-dts-server"
SERVER_PORT=9005

LOG_DIR="$BASE_DIR/logs"
PID_FILE="$LOG_DIR/feige-dts-server.pid"
TIMEOUT=${1:-30}

find_pid() {
    # 优先 PID 文件
    if [ -f "$PID_FILE" ]; then
        PID=$(cat "$PID_FILE")
        if kill -0 "$PID" 2>/dev/null; then
            echo "$PID"
            return 0
        fi
    fi
    # 回退：按端口找进程（Linux）
    if command -v ss >/dev/null 2>&1; then
        PID=$(ss -tlnp 2>/dev/null | grep ":$SERVER_PORT " | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2)
        [ -n "$PID" ] && { echo "$PID"; return 0; }
    fi
    if command -v netstat >/dev/null 2>&1; then
        PID=$(netstat -tlnp 2>/dev/null | grep ":$SERVER_PORT " | grep -o 'pid=[0-9]*' | head -1 | cut -d= -f2)
        [ -n "$PID" ] && { echo "$PID"; return 0; }
    fi
    return 1
}

PID=$(find_pid)
if [ -z "$PID" ]; then
    echo "[$APP_NAME] 未在运行"
    rm -f "$PID_FILE"
    exit 0
fi

echo "[$APP_NAME] 停止中 (PID: $PID)..."

# 先优雅退出（SIGTERM）
kill "$PID" 2>/dev/null || true

i=0
while [ $i -lt $TIMEOUT ]; do
    if ! kill -0 "$PID" 2>/dev/null; then
        echo "[$APP_NAME] 已停止"
        rm -f "$PID_FILE"
        exit 0
    fi
    sleep 1
    i=$((i+1))
done

# 超时强杀（SIGKILL）
echo "[$APP_NAME] 优雅退出超时（${TIMEOUT}s），强制结束..."
kill -9 "$PID" 2>/dev/null || true
sleep 2

if kill -0 "$PID" 2>/dev/null; then
    echo "[$APP_NAME] 强制结束失败，请手动处理 (PID: $PID)"
    exit 1
fi

echo "[$APP_NAME] 已停止"
rm -f "$PID_FILE"
exit 0
