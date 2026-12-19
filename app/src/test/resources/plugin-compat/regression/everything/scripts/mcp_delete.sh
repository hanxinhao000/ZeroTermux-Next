#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  mcp.call) zt_content "$(zt_json_string "delete: ${ZT_VALUE_text:-}")" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
