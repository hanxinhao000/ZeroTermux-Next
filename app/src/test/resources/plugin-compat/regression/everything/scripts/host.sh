#!/bin/sh
. "$ZT_PLUGIN_LIB"
cat >/dev/null
[ "$ZT_KIND" = action ] || { zt_fail "unsupported kind $ZT_KIND"; exit 0; }

# Each host call either succeeds or ends the run with the name of the call that failed.
need() {
  name=$1
  shift
  "$@" || { zt_fail "host call failed: $name"; exit 0; }
}

zt_status "notify"
need notify zt_notify "Everything" "Host tour" "everything-tour"
zt_status "clipboard"
need clipboard.set zt_clipboard_set "zt-everything"
clip=$(zt_clipboard_get) || { zt_fail "host call failed: clipboard.get"; exit 0; }
[ "$clip" = "zt-everything" ] || { zt_fail "clipboard mismatch"; exit 0; }
zt_status "vibrate"
need vibrate zt_vibrate 50
zt_status "share"
need share zt_share "zt-everything" "Everything"
zt_status "open"
need open zt_open "https://example.com/zt-everything"
zt_status "call"
reply=$(zt_call dev.zerotermux.test.dependency echo '{"text":"hello"}') \
  || { zt_fail "host call failed: call"; exit 0; }
case "$reply" in
  *"dependency:hello"*) ;;
  *) zt_fail "unexpected call reply"; exit 0 ;;
esac
# The secret is optional for the user, so an unset secret is reported, not failed.
if zt_secret test-token >/dev/null; then secret=set; else secret=unset; fi
zt_ok "host tour ok, secret $secret"
