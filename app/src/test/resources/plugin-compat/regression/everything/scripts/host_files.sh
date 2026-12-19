#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
[ "$ZT_KIND" = action ] || { zt_fail "unsupported kind $ZT_KIND"; exit 0; }
mkdir -p "$ZT_PLUGIN_DATA"
picked=$(zt_pick_file) || { zt_fail "no file picked"; exit 0; }
zt_status "picked"
printf 'everything\n' > "$ZT_PLUGIN_DATA/export.txt"
zt_save_file "$ZT_PLUGIN_DATA/export.txt" everything.txt text/plain \
  || { zt_fail "save was cancelled"; exit 0; }
zt_ok "file tour ok, picked $picked"
