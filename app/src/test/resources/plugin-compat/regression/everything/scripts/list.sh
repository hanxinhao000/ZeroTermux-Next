#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  panel.load)
    zt_status "loading"
    zt_ok_ex '"items":[{"id":"one","title":"First","subtitle":"selected row","selected":true},{"id":"two","title":"Second","subtitle":"plain row"}]'
    ;;
  panel.submit)
    zt_ok "list: item=$ZT_VALUE_item"
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
