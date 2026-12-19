#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
case "$ZT_KIND" in
  data.load)
    zt_data '{"foreground":"#C9D1D9","background":"#0D1117","cursor":"#58A6FF","ansi":["#484F58","#FF7B72","#3FB950","#D29922","#58A6FF","#BC8CFF","#39C5CF","#B1BAC4","#6E7681","#FFA198","#56D364","#E3B341","#79C0FF","#D2A8FF","#56D4DD","#F0F6FC"]}'
    ;;
  *) zt_fail "unsupported kind $ZT_KIND" ;;
esac
