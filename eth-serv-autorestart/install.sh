#!/bin/bash
# Installs automatic restart on eth-serv. Run from this folder: sudo bash install.sh
# 1) BYX node becomes a systemd service (starts at boot, restarts on crash, clean stop on shutdown)
# 2) the iMac powers on by itself after a power cut
# Nothing else is touched (SSH, Tailscale, firewall, pilot, console and other services stay as they are).
set -euo pipefail
cd "$(dirname "$0")"
[ "$(id -u)" -eq 0 ] || { echo "run with: sudo bash install.sh" >&2; exit 1; }
NODE=/home/buynnex/byx-node
LOG=/var/log/eth-serv-autorestart-install.log
exec > >(tee -a "$LOG") 2>&1
echo "== $(date -Is) install eth-serv-autorestart"
echo "== 1. checking files"
sha256sum -c SHA256SUMS
[ -x "$NODE/bin/byxd" ] || { echo "missing $NODE/bin/byxd" >&2; exit 1; }
command -v setpci >/dev/null || { echo "missing setpci (pciutils)" >&2; exit 1; }
sh ./eth-serv-power-restore.sh check
echo "== 2. saving what exists today (for rollback)"
mkdir -p /var/lib/eth-serv-autorestart
setpci -s 00:1f.0 0xa4.b > /var/lib/eth-serv-autorestart/original-0xa4
cp -p "$NODE/byx-node-ctl.sh" /var/lib/eth-serv-autorestart/byx-node-ctl.sh.nohup
echo "== 3. installing units"
install -m 0644 -o root -g root byx-node.service /etc/systemd/system/byx-node.service
install -m 0644 -o root -g root eth-serv-power-restore.service /etc/systemd/system/eth-serv-power-restore.service
install -m 0755 -o root -g root eth-serv-power-restore.sh /usr/local/sbin/eth-serv-power-restore
systemd-analyze verify /etc/systemd/system/byx-node.service /etc/systemd/system/eth-serv-power-restore.service || true
echo "== 4. stopping the old nohup node (clean SIGTERM)"
PIDF="$NODE/byxd.pid"
if [ -f "$PIDF" ] && kill -0 "$(cat "$PIDF")" 2>/dev/null; then
  P=$(cat "$PIDF"); kill -TERM "$P"
  i=0; while kill -0 "$P" 2>/dev/null && [ $i -lt 60 ]; do sleep 1; i=$((i+1)); done
  if kill -0 "$P" 2>/dev/null; then echo "node did not stop in 60 s; aborting before starting the service" >&2; exit 1; fi
  echo "old node stopped after ${i}s"
fi
rm -f "$PIDF"
install -m 0755 -o buynnex -g buynnex byx-node-ctl.sh "$NODE/byx-node-ctl.sh"
echo "== 5. starting services"
systemctl daemon-reload
systemctl enable --now byx-node.service
systemctl enable --now eth-serv-power-restore.service
echo "== 6. checking"
i=0; H=""
while [ $i -lt 45 ]; do
  H=$(curl -sf http://127.0.0.1:26657/status | grep -oE '"latest_block_height":"[0-9]+"' || true)
  [ -n "$H" ] && break; sleep 2; i=$((i+1))
done
systemctl --no-pager --lines=0 status byx-node.service | sed -n 1,4p
echo "node: ${H:-RPC not answering yet (see journalctl -u byx-node and $NODE/byxd.log)}"
/usr/local/sbin/eth-serv-power-restore check
echo "== done. Next: test with 'sudo reboot' (see LEIA-ME.md)"
