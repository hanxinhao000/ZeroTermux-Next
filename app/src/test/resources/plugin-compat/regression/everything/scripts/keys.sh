#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  data.load) zt_data '{"rows":[["ESC","TAB","CTRL"],["~","|","PGUP","PGDN"]]}' ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
