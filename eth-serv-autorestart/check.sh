#!/bin/sh
# Read-only check after a reboot or power cut. No sudo needed: sh check.sh
echo "uptime: $(uptime -p) (since $(uptime -s))"
echo "last boots:"; journalctl --list-boots --no-pager 2>/dev/null | tail -3
for u in byx-node eth-serv-power-restore eth-serv-console-display eth-serv-pixelboot-ui eth-serv-sentinel eth-serv-milestones chrony tailscaled ssh; do
  printf '%-28s %s\n' "$u" "$(systemctl is-active $u.service 2>/dev/null)"
done
echo "failed units:"; systemctl --failed --no-legend --no-pager | sed 's/^/  /'
curl -sf http://127.0.0.1:26657/status | grep -oE '"(network|latest_block_height|catching_up)":[^,]*' || echo "BYX node RPC not answering"
if [ "$(id -u)" -eq 0 ]; then /usr/local/sbin/eth-serv-power-restore check 2>/dev/null || echo "power-restore: not installed"
else echo "power-restore: service $(systemctl is-active eth-serv-power-restore.service) (exact register value: sudo sh check.sh)"; fi
