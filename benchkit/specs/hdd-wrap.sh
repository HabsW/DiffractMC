#!/usr/bin/env bash
# hdd-wrap.sh <mem> <command...>: run a command in a scope with a memory cap and a slow-HDD disk profile.
# 120 random IOPS and 110 MB/s each way on the device that holds the run directories (HDD_DEV, default /dev/nvme1n1).
M="$1"; shift; D="${HDD_DEV:-/dev/nvme1n1}"
exec systemd-run --user --scope -q --slice=bench.slice -p MemoryMax="$M" -p MemorySwapMax=0 \
  -p IOReadIOPSMax="$D 120" -p IOWriteIOPSMax="$D 120" -p IOReadBandwidthMax="$D 110M" -p IOWriteBandwidthMax="$D 110M" "$@"
