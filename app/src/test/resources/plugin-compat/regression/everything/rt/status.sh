#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  runtime.status)
    if [ -f "$ZT_PLUGIN_DATA/runtime-running" ]; then
      zt_ok_ex '"state":"running"'
    else
      zt_ok_ex '"state":"stopped"'
    fi
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
