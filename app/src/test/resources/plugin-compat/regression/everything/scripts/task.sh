#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
mkdir -p "$ZT_PLUGIN_DATA"
case "$ZT_KIND" in
  task.run) printf 'run\n' >> "$ZT_PLUGIN_DATA/task.log"; zt_ok "tick" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
