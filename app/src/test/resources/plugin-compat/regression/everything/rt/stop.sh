#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  runtime.stop) rm -f "$ZT_PLUGIN_DATA/runtime-running"; zt_ok "stopped" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
