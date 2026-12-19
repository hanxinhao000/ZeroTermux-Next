#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  panel.load)
    zt_ok_ex '"values":{"mirror":"tuna","note":"loaded","auto":true},"options":{"mirror":[{"value":"tuna","label":"TUNA"},{"value":"aliyun","label":"Aliyun"},{"value":"ustc","label":"USTC"}]}'
    ;;
  panel.submit)
    zt_ok "form: mirror=$ZT_VALUE_mirror note=$ZT_VALUE_note auto=$ZT_VALUE_auto"
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
