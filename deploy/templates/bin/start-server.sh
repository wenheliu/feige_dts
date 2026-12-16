#!/bin/sh
# ------------------------------------------------------------
# 飞鸽数据迁移平台（Feige DTS）启动脚本
# 用法: ./start-server.sh
# ------------------------------------------------------------
set -e

# 部署根目录（脚本所在目录的上一级）
BASE_DIR=$(cd "$(dirname "$0")/.." && pwd)
APP_NAME="feige-dts-server"
MAIN_CLASS="com.feige.dts.admin.FeigeDtsApplication"
SERVER_PORT=9005

# Java 路径（如不在 PATH，请修改）
JAVA_CMD=${JAVA_HOME:+$JAVA_HOME/bin/}java

# JVM 参数（与 Windows 版一致）
JAVA_OPTS="-Xms512m -Xmx1g -Dfile.encoding=UTF-8"

# 数据库连接（通过环境变量注入，也可在外部 export 覆盖）
DB_HOST=${DB_HOST:-127.0.0.1}
DB_PORT=${DB_PORT:-3306}
DB_DATABASE=${DB_DATABASE:-feige_dts}
DB_USERNAME=${DB_USERNAME:-username}
DB_PASSWORD=${DB_PASSWORD:-password}

export DB_HOST DB_PORT DB_DATABASE DB_USERNAME DB_PASSWORD

# classpath：conf 优先，其次 lib 下全部 jar
CLASSPATH="$BASE_DIR/conf:$BASE_DIR/lib/*"

LOG_DIR="$BASE_DIR/logs"
PID_FILE="$LOG_DIR/feige-dts-server.pid"
STDOUT_LOG="$LOG_DIR/console.out"
STDERR_LOG="$LOG_DIR/console.err"

mkdir -p "$LOG_DIR"

# 已在运行则退出
if [ -f "$PID_FILE" ]; then
    OLD_PID=$(cat "$PID_FILE")
    if kill -0 "$OLD_PID" 2>/dev/null; then
        echo "[$APP_NAME] 已在运行 (PID: $OLD_PID)，如需重启请先执行 stop-server.sh"
        exit 1
    fi
fi

# 端口占用检查
if (echo >/dev/tcp/127.0.0.1/$SERVER_PORT) 2>/dev/null; then
    echo "[$APP_NAME] 端口 $SERVER_PORT 已被占用"
    exit 1
fi

echo "[$APP_NAME] 启动中..."
echo "  目录: $BASE_DIR"
echo "  数据库: $DB_HOST:$DB_PORT/$DB_DATABASE"

nohup "$JAVA_CMD" $JAVA_OPTS \
    -Dserver.port=$SERVER_PORT \
    -Dlog.path="$LOG_DIR" \
    -Ddata.path="$BASE_DIR/data" \
    -Duser.dir="$BASE_DIR" \
    -Dlogging.config="$BASE_DIR/conf/logback.xml" \
    -Dmail.username="${MAIL_USERNAME:-your-mail-account}" \
    -Dmail.password="${MAIL_PASSWORD:-your-mail-password}" \
    -cp "$CLASSPATH" \
    "$MAIN_CLASS" \
    > "$STDOUT_LOG" 2> "$STDERR_LOG" &

NEW_PID=$!
echo "$NEW_PID" > "$PID_FILE"
echo "[$APP_NAME] PID: $NEW_PID"

# 等待启动完成（最多 60 秒）
echo "[$APP_NAME] 等待启动..."
i=0
while [ $i -lt 60 ]; do
    if ! kill -0 "$NEW_PID" 2>/dev/null; then
        echo "[$APP_NAME] 启动失败，请查看日志:"
        echo "  $STDERR_LOG"
        rm -f "$PID_FILE"
        exit 1
    fi
    if (echo >/dev/tcp/127.0.0.1/$SERVER_PORT) 2>/dev/null; then
        echo "[$APP_NAME] 启动成功 (PID: $NEW_PID, 端口: $SERVER_PORT)"
        exit 0
    fi
    sleep 2
    i=$((i+2))
done

echo "[$APP_NAME] 60 秒内端口未就绪，请查看日志确认状态:"
echo "  $STDOUT_LOG"
exit 1
