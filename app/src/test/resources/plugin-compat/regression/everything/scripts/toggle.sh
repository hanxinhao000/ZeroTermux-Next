#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
mkdir -p "$ZT_PLUGIN_DATA"
flag="$ZT_PLUGIN_DATA/flag"
case "$ZT_KIND" in
  info)
    if [ -f "$flag" ]; then zt_checked true; else zt_checked false; fi
    ;;
  action)
    if [ -f "$flag" ]; then
      rm -f "$flag"
      zt_ok "flag off"
    else
      : > "$flag"
      zt_ok "flag on"
    fi
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
