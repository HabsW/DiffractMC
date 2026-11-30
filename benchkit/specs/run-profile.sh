#!/usr/bin/env bash
# Run a campaign on an emulated machine profile.
#   run-profile.sh <low2|low4|high16> <campaign> <spec> <reps>
# low2  : 2 physical cores of CCD1 (no V-cache), a cache-thrashing dd + busy loop on each SMT sibling (weak cores,
#         ~4.7x slower than a V-cache core in Minecraft), 2 GB memory cap for the server, 1200M heap.
# low4  : same with 4 cores and a 4 GB cap, 2500M heap.
# high16: CCD0 (8 cores / 16 threads, V-cache) to itself, 6G heap.
# Bots run on CCD0 for low profiles and on CCD1 for high16. The caller keeps the desktop off these cpus.
# Env passed through to run-busy.sh (ROLES, TEMPLATE, WARMUP, MEASURE, ...). XMX/MEM override the profile.
set -uo pipefail
KIT="$(cd "$(dirname "$0")/.." && pwd)"
PROFILE="${1:?profile}"; CAMPAIGN="${2:?campaign}"; SPEC="${3:?spec}"; REPS="${4:-1}"
B=()
burn() { for c in "$@"; do
  taskset -c "$c" dd if=/dev/zero of=/dev/null bs=32M 2>/dev/null & B+=($!)
  taskset -c "$c" python3 -c 'while 1: pass' & B+=($!)
done; }
trap 'kill "${B[@]}" 2>/dev/null' EXIT
case "$PROFILE" in
  low2) export SERVER_CPUS=8,9 BOT_CPUS=0-3,16-19; MEM="${MEM:-2G}"; export XMX="${XMX:-1200M}"; burn 24 25 ;;
  low4) export SERVER_CPUS=8-11 BOT_CPUS=0-3,16-19; MEM="${MEM:-4G}"; export XMX="${XMX:-2500M}"; burn 24 25 26 27 ;;
  high16) export SERVER_CPUS=0-7,16-23 BOT_CPUS=8-11,24-27; MEM="${MEM:-16G}"; export XMX="${XMX:-6G}" ;;
  *) echo "unknown profile $PROFILE"; exit 2 ;;
esac
# HDD=1: the server process gets a slow-hard-disk profile (hdd-wrap.sh)
if [[ "${HDD:-0}" == 1 ]]; then export SERVER_WRAP="$KIT/specs/hdd-wrap.sh $MEM"; else export SERVER_WRAP="systemd-run --user --scope -q --slice=bench.slice -p MemoryMax=$MEM -p MemorySwapMax=0"; fi
echo "PROFILE $PROFILE cpus=$SERVER_CPUS mem=$MEM xmx=$XMX $(date +%FT%T)"
CAMPAIGN="$CAMPAIGN" "$KIT/scripts/campaign.sh" "$SPEC" "$REPS"
echo "PROFILE-DONE $PROFILE $CAMPAIGN $(date +%FT%T)"
