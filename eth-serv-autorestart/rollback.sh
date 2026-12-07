#!/bin/sh
# Undoes install.sh: sudo sh rollback.sh
set -eu
[ "$(id -u)" -eq 0 ] || { echo "run with: sudo sh rollback.sh" >&2; exit 1; }
NODE=/home/buynnex/byx-node
S=/var/lib/eth-serv-autorestart
echo "== $(date -Is) rollback eth-serv-autorestart"
systemctl disable --now byx-node.service eth-serv-power-restore.service 2>/dev/null || true
if [ -f "$S/original-0xa4" ]; then
  orig=$(cat "$S/original-0xa4")
  if [ $((0x$orig & 1)) -eq 1 ]; then setpci -s 00:1f.0 0xa4.b=01:01; fi
fi
rm -f /etc/systemd/system/byx-node.service /etc/systemd/system/eth-serv-power-restore.service /usr/local/sbin/eth-serv-power-restore
systemctl daemon-reload
if [ -f "$S/byx-node-ctl.sh.nohup" ]; then install -m 0755 -o buynnex -g buynnex "$S/byx-node-ctl.sh.nohup" "$NODE/byx-node-ctl.sh"; fi
runuser -u buynnex -- sh "$NODE/byx-node-ctl.sh" start
echo "== rolled back: node runs again the old way (nohup), power-restore setting restored"
