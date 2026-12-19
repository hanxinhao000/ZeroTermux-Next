#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
mkdir -p "$ZT_PLUGIN_DATA"
printf '%s\n' "$ZT_KIND" >> "$ZT_PLUGIN_DATA/hooks.log"
zt_ok "hook $ZT_KIND"
