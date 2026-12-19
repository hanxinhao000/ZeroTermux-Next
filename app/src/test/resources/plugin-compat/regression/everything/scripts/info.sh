#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  info) zt_text "everything ready" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
