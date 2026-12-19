#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  terminalStatus)
    printf '%s\n' '{"status":"everything status","action":"toggle-flag"}'
    # Resident: the app ends the process when the terminal session closes.
    while :; do sleep 60; done
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
