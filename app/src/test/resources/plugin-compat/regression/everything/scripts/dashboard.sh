#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  ui.load)
    zt_ok_ex '"values":{"current":"loaded","custom":"from script","timeout":10,"auto":true,"protocol":"https","distros":["debian","ubuntu"],"threshold":50,"work":0.4},"options":{"distros":[{"value":"debian","label":"Debian"},{"value":"ubuntu","label":"Ubuntu"},{"value":"alpine","label":"Alpine"}]},"items":[{"id":"one","title":"First","subtitle":"row one"},{"id":"two","title":"Second","subtitle":"row two"}]'
    ;;
  ui.event)
    case "$ZT_VALUE_component" in
      refresh)
        zt_status "refreshing"
        zt_progress 0.5
        zt_ui_update values='{"work":0.5}'
        zt_ok_ex '"values":{"current":"refreshed","work":1},"message":"refreshed"'
        ;;
      results)
        zt_ok_ex "\"page\":\"detail\",\"message\":$(zt_json_string "picked $ZT_VALUE_item")"
        ;;
      row)
        zt_ok_ex '"close":true,"message":"applied"'
        ;;
      *) zt_fail "unknown component $ZT_VALUE_component" ;;
    esac
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
