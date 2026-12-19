#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  ui.load) zt_ok_ex '"values":{"note":"detail loaded"}' ;;
  ui.event) zt_ok_ex '"close":true,"message":"finished"' ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
