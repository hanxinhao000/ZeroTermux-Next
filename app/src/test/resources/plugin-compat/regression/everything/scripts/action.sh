#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  action)
    zt_status "working"
    zt_progress 0.5
    zt_progress 1
    zt_ok "action ok"
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
