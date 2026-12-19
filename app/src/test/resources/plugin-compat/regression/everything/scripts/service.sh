#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  service.start)
    zt_status "starting"
    zt_ok_ex '"open":"https://example.com/zt-everything"'
    # The reply above is final; the script stays alive as the supervisor process.
    zt_status "serving"
    zt_progress 1
    while :; do sleep 60; done
    ;;
  service.stop) zt_ok "stopped" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
