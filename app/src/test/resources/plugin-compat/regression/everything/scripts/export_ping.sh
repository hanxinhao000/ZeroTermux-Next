#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  call) zt_content "$(zt_json_string "everything:ping")" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
