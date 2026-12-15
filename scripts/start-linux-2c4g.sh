#!/usr/bin/env bash
set -euo pipefail

# ============================================================================
# LexGuard AI · 2核4G Linux 服务器错峰低内存启动脚本
# 用法：在项目根目录执行  bash scripts/start-linux-2c4g.sh
# 前提：
#   1. 已配置 4GB Swap 与 vm.max_map_count=262144
#   2. 根目录已创建 .env（参考 .env.example，设置 LEXGUARD_DATA_DIR=/opt/lexguard/data 等）
#   3. 4 个 Spring Boot JAR 已提前在本地构建并上传至对应 target/ 或 deploy/jars/ 目录
# ============================================================================

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "${ROOT_DIR}"
ENV_FILE="${ROOT_DIR}/.env"
COMPOSE_FILE="${ROOT_DIR}/docker/docker-compose.yml"
LOG_DIR="${ROOT_DIR}/logs"
PID_FILE="${ROOT_DIR}/.lexguard-linux-pids"

mkdir -p "${LOG_DIR}"

if [[ ! -f "${ENV_FILE}" ]]; then
  echo "[ERROR] 未找到 ${ENV_FILE}，请先复制 .env.example 并填写真实配置。" >&2
  exit 1
fi

# 检查 Swap（2C4G 强烈建议 >= 2GB，推荐 4GB）
SWAP_MB=$(free -m | awk '/^Swap:/ {print $2}')
if [[ "${SWAP_MB:-0}" -lt 2048 ]]; then
  echo "[WARN] 当前 Swap 仅 ${SWAP_MB:-0} MB！2核4G 服务器未开 4GB Swap 时启动峰值极易触发 OOM。"
  echo "       建议先执行：sudo fallocate -l 4G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile"
fi

# 加载 .env 供路径与检查使用
set -a
# shellcheck disable=SC1090
source "${ENV_FILE}"
set +a

DATA_DIR="${LEXGUARD_DATA_DIR:-/opt/lexguard/data}"
mkdir -p "${DATA_DIR}/mysql/data" "${DATA_DIR}/mysql/logs" \
         "${DATA_DIR}/redis/data" \
         "${DATA_DIR}/es/data" "${DATA_DIR}/es/logs" "${DATA_DIR}/es/plugins/analysis-ik" \
         "${DATA_DIR}/neo4j/data" "${DATA_DIR}/neo4j/logs" \
         "${DATA_DIR}/nacos/data" "${DATA_DIR}/nacos/logs"

wait_container_healthy() {
  local container="$1"
  local max_sec="${2:-120}"
  echo "  -> 等待容器 ${container} 就绪（最长 ${max_sec}s）..."
  for ((i=1; i<=max_sec; i++)); do
    status=$(docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "${container}" 2>/dev/null || echo "starting")
    if [[ "${status}" == "healthy" ]]; then
      echo "     ${container} 已 healthy！"
      return 0
    fi
    sleep 2
  done
  echo "[ERROR] 容器 ${container} 启动超时，请查看 docker logs ${container}" >&2
  exit 1
}

wait_http_ok() {
  local name="$1"
  local url="$2"
  local log_path="$3"
  local max_sec="${4:-90}"
  echo "  -> 等待 ${name} 健康检查 ${url}（最长 ${max_sec}s）..."
  for ((i=1; i<=max_sec; i++)); do
    if curl -sf "${url}" >/dev/null 2>&1; then
      echo "     ${name} 就绪！"
      return 0
    fi
    sleep 1
  done
  echo "[ERROR] ${name} 启动超时，请查看 ${log_path}" >&2
  exit 1
}

find_jar() {
  local module="$1"
  local p1="${ROOT_DIR}/${module}/target/${module}-1.0.0-SNAPSHOT.jar"
  local p2="${ROOT_DIR}/jars/${module}-1.0.0-SNAPSHOT.jar"
  if [[ -f "${p1}" ]]; then
    echo "${p1}"
  elif [[ -f "${p2}" ]]; then
    echo "${p2}"
  else
    echo "[ERROR] 未找到 ${module} JAR（检查 ${p1} 或 ${p2}）" >&2
    exit 1
  fi
}

echo "[1/6] 错峰拉起 5 大 Docker 中间件（避免 2 核并发拉起 CPU/内存打满）..."
docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d mysql redis
wait_container_healthy "lexguard-redis" 40
wait_container_healthy "lexguard-mysql" 120

docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d nacos
wait_container_healthy "lexguard-nacos" 120

docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d elasticsearch
wait_container_healthy "lexguard-es" 150

docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" up -d neo4j
wait_container_healthy "lexguard-neo4j" 120

BIZ_JAR=$(find_jar "lexguard-biz-server")
RAG_JAR=$(find_jar "lexguard-rag-server")
MCP_JAR=$(find_jar "lexguard-mcp-server")
AI_JAR=$(find_jar "lexguard-ai-server")

# 若已有历史 Java 进程在运行，先优雅停掉避免端口冲突
if [[ -f "${PID_FILE}" ]]; then
  bash "${ROOT_DIR}/scripts/stop-linux.sh" >/dev/null 2>&1 || true
fi

: > "${PID_FILE}"

echo "[2/6] 启动 lexguard-biz-server (8083 · Xmx192m)..."
nohup java -Xms96m -Xmx192m -XX:MaxMetaspaceSize=144m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC \
  -jar "${BIZ_JAR}" --server.address=127.0.0.1 > "${LOG_DIR}/biz-server.out.log" 2>&1 &
BIZ_PID=$!
echo "biz=${BIZ_PID}" >> "${PID_FILE}"
wait_http_ok "lexguard-biz-server (8083)" "http://127.0.0.1:8083/api/biz/health" "${LOG_DIR}/biz-server.out.log" 90

echo "[3/6] 启动 lexguard-rag-server (8084 · Xmx256m)..."
nohup java -Xms128m -Xmx256m -XX:MaxMetaspaceSize=144m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC \
  -jar "${RAG_JAR}" --server.address=127.0.0.1 > "${LOG_DIR}/rag-server.out.log" 2>&1 &
RAG_PID=$!
echo "rag=${RAG_PID}" >> "${PID_FILE}"
wait_http_ok "lexguard-rag-server (8084)" "http://127.0.0.1:8084/api/rag/health" "${LOG_DIR}/rag-server.out.log" 90

echo "[4/6] 启动 lexguard-mcp-server (8082 · Xmx128m)..."
nohup java -Xms64m -Xmx128m -XX:MaxMetaspaceSize=112m -XX:ReservedCodeCacheSize=32m -Xss512k -XX:+UseSerialGC \
  -jar "${MCP_JAR}" --server.address=127.0.0.1 > "${LOG_DIR}/mcp-server.out.log" 2>&1 &
MCP_PID=$!
echo "mcp=${MCP_PID}" >> "${PID_FILE}"
wait_http_ok "lexguard-mcp-server (8082)" "http://127.0.0.1:8082/api/mcp/health" "${LOG_DIR}/mcp-server.out.log" 75

echo "[5/6] 启动 lexguard-ai-server (8081 · Xmx256m)..."
nohup java -Xms128m -Xmx256m -XX:MaxMetaspaceSize=160m -XX:ReservedCodeCacheSize=48m -Xss512k -XX:+UseSerialGC \
  -jar "${AI_JAR}" --server.address=127.0.0.1 > "${LOG_DIR}/ai-server.out.log" 2>&1 &
AI_PID=$!
echo "ai=${AI_PID}" >> "${PID_FILE}"
wait_http_ok "lexguard-ai-server (8081)" "http://127.0.0.1:8081/api/health" "${LOG_DIR}/ai-server.out.log" 90

echo "[6/6] 全链路启动完成！当前内存占用概览："
free -h
echo "============================================================"
echo "  LexGuard AI (2C4G 低内存模式) 已就绪！"
echo "  前端请通过 Nginx 托管 lexguard-web/dist（参考 lexguard-web/nginx.conf.example）"
echo "  停止服务：bash scripts/stop-linux.sh      (加 --all 同时停 5 个 Docker 中间件)"
echo "============================================================"
