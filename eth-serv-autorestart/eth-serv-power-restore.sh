#!/bin/sh
# Makes the iMac (Z68 PCH, LPC 00:1f.0) power on by itself when electricity comes back after a cut.
# Register GEN_PMCON_3 (0xA4), bit 0 = AFTERG3_EN: 1 = stay off after power loss, 0 = power on.
# Only bit 0 is changed (value:mask). The setting can be lost if the RTC battery is weak, so it runs at every boot.
set -eu
DEV=00:1f.0
ID=$(setpci -s "$DEV" 0x00.l)
case "$ID" in
  1c448086) ;;  # Intel Z68 LPC (vendor 8086, device 1c44)
  *) echo "power-restore: unexpected LPC id $ID, not touching it" >&2; exit 1;;
esac
case "${1:-apply}" in
  check)
    v=$(setpci -s "$DEV" 0xa4.b)
    if [ $((0x$v & 1)) -eq 0 ]; then echo "power-restore: ON (powers on after a power cut) [0xa4=$v]"; else echo "power-restore: OFF (stays off after a power cut) [0xa4=$v]"; fi;;
  apply)
    setpci -s "$DEV" 0xa4.b=00:01
    echo "power-restore: applied [0xa4=$(setpci -s "$DEV" 0xa4.b)]";;
  *) echo "usage: $0 check|apply" >&2; exit 2;;
esac
