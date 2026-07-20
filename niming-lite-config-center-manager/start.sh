#!/bin/bash
# 启动配置中心管理后台
# 用法：./start.sh [port] [redis-db]
#
# manager 启动仅依赖 namespace 根密钥存储目录：
#   NAMESPACE_ROOT_KEY_DIR=/secure/keys ./start.sh
#
# 若 NAMESPACE_ROOT_KEY_DIR 使用相对路径，则相对于当前脚本所在目录解析。
# 注意：keys/ 目录含私钥，已被 .gitignore 忽略，切勿提交。

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
PORT=${1:-8081}
REDIS_DB=${2:-3}

# namespace 根密钥文件存储目录（必需）。默认相对脚本目录下的 keys/，
# 生产环境请通过环境变量指向安全挂载路径（如 /secure/keys）。
NAMESPACE_ROOT_KEY_DIR=${NAMESPACE_ROOT_KEY_DIR:-keys}
if [ "${NAMESPACE_ROOT_KEY_DIR#/}" = "$NAMESPACE_ROOT_KEY_DIR" ]; then
  NAMESPACE_ROOT_KEY_DIR="$SCRIPT_DIR/$NAMESPACE_ROOT_KEY_DIR"
fi

JAR=$(ls "$SCRIPT_DIR"/target/niming-lite-config-center-manager-*.jar 2>/dev/null | grep -v sources | tail -1)

if [ -z "$JAR" ]; then
  echo "ERROR: 未找到 JAR 文件，请先执行 mvn package"
  exit 1
fi

echo "启动 manager 服务..."
echo "  JAR:          $JAR"
echo "  端口:          $PORT"
echo "  Redis DB:     $REDIS_DB"
echo "  密钥目录:      $NAMESPACE_ROOT_KEY_DIR"

if [ ! -d "$NAMESPACE_ROOT_KEY_DIR" ]; then
  echo "创建密钥目录: $NAMESPACE_ROOT_KEY_DIR"
  mkdir -p "$NAMESPACE_ROOT_KEY_DIR" || exit 1
fi

cd "$SCRIPT_DIR" || exit 1
java -jar "$JAR" \
     --server.port="$PORT" \
     --spring.redis.database="$REDIS_DB" \
     --niming.lite.config.center.namespace-root-key-dir="$NAMESPACE_ROOT_KEY_DIR"
