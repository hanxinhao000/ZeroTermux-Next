#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  action)
    zt_ok_ex "\"apply\":$(zt_apply fontSize=16 extraKeys='{"rows":[["ESC","TAB"],["-","/"]]}'),\"message\":$(zt_json_string 'apply requested')"
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
