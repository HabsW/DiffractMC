#!/usr/bin/env bash
# Kill leftover bench processes (runner scripts, servers, bots). Matches argv exactly; never itself.
self=$$; parent=$PPID
for p in $(pgrep -x java) $(pgrep -x bash); do
  [[ "$p" == "$self" || "$p" == "$parent" ]] && continue
  cmd="$(tr '\0' ' ' < /proc/$p/cmdline 2>/dev/null)"
  case "$cmd" in
    *java*bench.out=*|*diffluence.loadgen.LoadGen*|bash\ *scripts/run-busy.sh*|bash\ *scripts/campaign.sh*|*hostnoise.py*)
      echo "kill $p: ${cmd:0:90}"; kill "$p" 2>/dev/null ;;
  esac
done
sleep 8
for p in $(pgrep -x java); do
  cmd="$(tr '\0' ' ' < /proc/$p/cmdline 2>/dev/null)"
  case "$cmd" in *bench.out=*|*diffluence.loadgen.LoadGen*) kill -9 "$p" 2>/dev/null; echo "kill -9 $p";; esac
done
