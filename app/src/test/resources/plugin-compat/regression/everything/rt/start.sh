#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
mkdir -p "$ZT_PLUGIN_DATA"
case "$ZT_KIND" in
  runtime.start)
    : > "$ZT_PLUGIN_DATA/runtime-running"
    zt_ok_ex '"command":"echo everything runtime"'
    # The reply above is final; the script stays alive as the supervisor process.
    while :; do sleep 60; done
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
