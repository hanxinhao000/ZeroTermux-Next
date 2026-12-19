#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  action)
    zt_ok_ex "\"environment\":$(zt_environment name='Everything environment'),\"message\":$(zt_json_string 'rename requested')"
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
