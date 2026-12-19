#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
mkdir -p "$ZT_PLUGIN_DATA"
case "$ZT_KIND" in
  task.run) printf 'boot\n' >> "$ZT_PLUGIN_DATA/boot.log"; zt_ok "boot marked" ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
