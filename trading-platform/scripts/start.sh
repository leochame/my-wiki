#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ENV_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/northstar"
ENV_FILE="${NORTHSTAR_ENV_FILE:-$ENV_DIR/runtime.env}"
MODE="${1:-run}"

case "$MODE" in
  --init-env)
    mkdir -p "$ENV_DIR"
    chmod 700 "$ENV_DIR"
    if [[ -f "$ENV_FILE" ]]; then
      echo "已存在外部配置文件：${ENV_FILE}（未覆盖）"
    else
      cp "$ROOT_DIR/.env.example" "$ENV_FILE"
      chmod 600 "$ENV_FILE"
      echo "已生成外部配置文件模板：${ENV_FILE}（权限 600）"
      echo "请用本地编辑器填入真实凭证，不要提交到 Vault。"
    fi
    exit 0
    ;;
  run|--check|--rebuild)
    exec "${ROOT_DIR}/../assistant-studio/scripts/start.sh" "${MODE}"
    ;;
  *)
    printf '%s\n' '用法: ./scripts/start.sh [run | --rebuild | --init-env | --check]' >&2
    exit 1
    ;;
esac
