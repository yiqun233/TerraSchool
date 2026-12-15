#!/usr/bin/env bash
set -euo pipefail
base="http://127.0.0.1:${1:?缺少端口}"
body=$(mktemp)
trap 'rm -f "$body"' EXIT
for i in {1..15}; do
  if [[ $(curl -sS --max-time 4 -o /dev/null -w '%{http_code}' "$base/healthz") == 200 ]] &&
     [[ $(curl -sS --max-time 4 -o "$body" -w '%{http_code}' "$base/") == 200 ]] &&
     grep -qi '<html' "$body" &&
     [[ $(curl -sS --max-time 4 -o "$body" -w '%{http_code}' "$base/api/session/me") == 401 ]] &&
     grep -q AUTHENTICATION_REQUIRED "$body"; then
    echo "测试环境入口、首页和会话接口检查通过"
    exit 0
  fi
  sleep 2
done
echo "测试环境冒烟检查失败" >&2
exit 1
