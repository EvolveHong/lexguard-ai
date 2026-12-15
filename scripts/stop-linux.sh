#!/usr/bin/env bash
set -euo pipefail

# ============================================================================
# LexGuard AI · Linux 停止脚本
# 用法：
#   bash scripts/stop-linux.sh         仅停止 4 个 Java 微服务
#   bash scripts/stop-linux.sh --all   同时停止 5 个 Docker 中间件
# ============================================================================

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
PID_FILE="${ROOT_DIR}/.lexguard-linux-pids"
ENV_FILE="${ROOT_DIR}/.env"
COMPOSE_FILE="${ROOT_DIR}/docker/docker-compose.yml"

if [[ -f "${PID_FILE}" ]]; then
  # 倒序停止：8081 -> 8082 -> 8084 -> 8083
  tac "${PID_FILE}" | while IFS='=' read -r name pid; do
    if [[ -n "${pid:-}" ]] && kill -0 "${pid}" 2>/dev/null; then
      echo "正在停止 ${name} (PID=${pid})..."
      kill "${pid}" || true
      sleep 1
      if kill -0 "${pid}" 2>/dev/null; then
        kill -9 "${pid}" || true
      fi
    fi
  done
  rm -f "${PID_FILE}"
else
  echo "未找到 ${PID_FILE}，跳过 Java 进程停止。"
fi

if [[ "${1:-}" == "--all" ]]; then
  echo "正在停止 5 大 Docker 中间件..."
  if [[ -f "${ENV_FILE}" ]]; then
    docker compose --env-file "${ENV_FILE}" -f "${COMPOSE_FILE}" stop
  else
    docker compose -f "${COMPOSE_FILE}" stop
  fi
fi

echo "停止完成。"
