#!/bin/sh
# BYX devnet node on eth-serv. Since 2026-12-06 it runs as the systemd service byx-node.service
# (starts at boot, restarts on crash). This script is a thin wrapper kept for habit.
case "$1" in
  start) sudo systemctl start byx-node.service ;;
  stop) sudo systemctl stop byx-node.service ;;
  restart) sudo systemctl restart byx-node.service ;;
  status)
    systemctl --no-pager --lines=0 status byx-node.service | sed -n 1,4p
    curl -sf http://127.0.0.1:26657/status | grep -oE '"(network|latest_block_height|catching_up)":[^,]*' ;;
  *) echo "usage: $0 start|stop|restart|status"; exit 2;;
esac
