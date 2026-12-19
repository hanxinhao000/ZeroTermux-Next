#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  mcp.call) zt_content "{\"tier\":\"operate\",\"echo\":$(zt_json_string "${ZT_VALUE_text:-}")}" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
