#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  action) zt_ok "action ok" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
