#!/usr/bin/env bash
set -euo pipefail

adb_cmd=(adb)
if [[ -n "${ADB_SERIAL:-}" ]]; then
  adb_cmd+=(-s "$ADB_SERIAL")
fi
local_port="${WEMIKA_MAGPIE_PORT:-3425}"

case "${1:-start}" in
  start)
    "${adb_cmd[@]}" reverse "tcp:${local_port}" "tcp:${local_port}"
    "${adb_cmd[@]}" shell "curl -fsS --max-time 8 http://127.0.0.1:${local_port}/v1/models >/dev/null"
    echo "WeMika relay ready: http://127.0.0.1:${local_port}/v1"
    ;;
  status)
    "${adb_cmd[@]}" reverse --list
    ;;
  stop)
    "${adb_cmd[@]}" reverse --remove "tcp:${local_port}"
    ;;
  *)
    echo "usage: $0 {start|status|stop}" >&2
    exit 2
    ;;
esac
