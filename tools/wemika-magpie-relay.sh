#!/usr/bin/env bash
set -euo pipefail

serial="${ADB_SERIAL:-127a381e}"
local_port="${WEMIKA_MAGPIE_PORT:-3425}"

case "${1:-start}" in
  start)
    adb -s "$serial" reverse "tcp:${local_port}" "tcp:${local_port}"
    adb -s "$serial" shell "curl -fsS --max-time 8 http://127.0.0.1:${local_port}/v1/models >/dev/null"
    echo "WeMika relay ready: http://127.0.0.1:${local_port}/v1"
    ;;
  status)
    adb -s "$serial" reverse --list
    ;;
  stop)
    adb -s "$serial" reverse --remove "tcp:${local_port}"
    ;;
  *)
    echo "usage: $0 {start|status|stop}" >&2
    exit 2
    ;;
esac
