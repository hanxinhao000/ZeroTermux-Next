# zt.sh — helpers for plugin scripts (doc/plugins.md, "Script helpers").
# Bound into every environment at $ZT_PLUGIN_LIB; source it once per script:
#   . "$ZT_PLUGIN_LIB"
# POSIX sh and busybox applets only: no jq, python or bashisms.

# Literal control characters the case patterns below match. Command substitution
# strips trailing newlines, so the newline stays a quoted literal and the rest
# come from printf (none of them is a newline).
_zt_nl='
'
_zt_tab=$(printf '\t')
_zt_cr=$(printf '\r')
_zt_bs=$(printf '\b')
_zt_ff=$(printf '\f')
# A literal backslash for the case pattern below. Quoting it inline is not
# portable: some shells read '\\' as two backslashes, others as an escaped
# one, so the match goes through a variable instead.
_zt_bk='\'

# Prints $1 as a JSON string literal, quotes included: escapes '"', '\', the
# named control characters and every other C0 control or DEL as \uXXXX, and
# leaves everything else — printable ASCII and UTF-8 text included — untouched.
zt_json_string() {
    _zt_in=$1
    _zt_out='"'
    while [ -n "$_zt_in" ]; do
        _zt_c=${_zt_in%"${_zt_in#?}"}
        _zt_in=${_zt_in#?}
        case "$_zt_c" in
            '"') _zt_out="$_zt_out\\\"" ;;
            "$_zt_bk") _zt_out="$_zt_out\\\\" ;;
            "$_zt_nl") _zt_out="$_zt_out\\n" ;;
            "$_zt_tab") _zt_out="$_zt_out\\t" ;;
            "$_zt_cr") _zt_out="$_zt_out\\r" ;;
            "$_zt_bs") _zt_out="$_zt_out\\b" ;;
            "$_zt_ff") _zt_out="$_zt_out\\f" ;;
            [[:cntrl:]])
                # printf's "'x" idiom gives the byte's numeric value (POSIX).
                _zt_v=$(printf '%d' "'$_zt_c")
                _zt_out="$_zt_out\\u$(printf '%04x' "$_zt_v")" ;;
            *) _zt_out="$_zt_out$_zt_c" ;;
        esac
    done
    _zt_out="$_zt_out\""
    printf '%s' "$_zt_out"
}

# Emits {"progress":<0..1|null>} as one event line; anything else returns 1
# without output so a bad value cannot corrupt the response stream.
zt_progress() {
    case $1 in
        null) printf '{"progress":null}\n' ;;
        # Rejects anything but a JSON number in 0..1: stray characters, empty
        # or dot-only text, doubled/edge dots, leading zeros, an integer part
        # above 1 and a fraction above 0 on a leading 1.
        ''|*[!0-9.]*|*.*.*|[.]*|*.|0[0-9]*|[2-9]*|[0-9][0-9]*|1.*[1-9]*) return 1 ;;
        *) printf '{"progress":%s}\n' "$1" ;;
    esac
}

# Emits {"status":"<text>"} — a progress event carrying a short status line.
zt_status() { printf '{"status":%s}\n' "$(zt_json_string "$1")"; }

# Emits the final {"ok":true} response, with "message" when one is given.
zt_ok() {
    if [ $# -eq 0 ]; then
        printf '{"ok":true}\n'
    else
        printf '{"ok":true,"message":%s}\n' "$(zt_json_string "$1")"
    fi
}

# Emits the final {"ok":false,"error":"<text>"} response.
zt_fail() { printf '{"ok":false,"error":%s}\n' "$(zt_json_string "$1")"; }

# Emits {"ok":true,"text":"<text>"} — the info response.
zt_text() { printf '{"ok":true,"text":%s}\n' "$(zt_json_string "$1")"; }

# Emits {"open":"<uri>"} — an event line asking the app to open a URI.
zt_open() { printf '{"open":%s}\n' "$(zt_json_string "$1")"; }

# Prints the text of the first locale=<text> argument whose locale is $ZT_LOCALE,
# then its language part, then "en". Prints nothing and returns 1 when none
# matches; the text may contain '=' and spaces, the locale may not.
zt_pick() {
    _zt_want_lang=${ZT_LOCALE%%-*}
    for _zt_want in "$ZT_LOCALE" "$_zt_want_lang" "en"; do
        [ -n "$_zt_want" ] || continue
        for _zt_arg in "$@"; do
            case $_zt_arg in
                "$_zt_want"=*) printf '%s' "${_zt_arg#*=}"; return 0 ;;
            esac
        done
    done
    return 1
}
