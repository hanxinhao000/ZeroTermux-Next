#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
mkdir -p "$ZT_PLUGIN_DATA"
case "$ZT_KIND" in
  runtime.create) : > "$ZT_PLUGIN_DATA/runtime-created"; zt_ok "created" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
