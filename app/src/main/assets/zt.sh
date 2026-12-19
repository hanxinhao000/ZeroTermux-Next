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

# Emits {"open":"<uri>"} when no host channel is active, or asks the host
# channel to open the URI when $ZT_HOST_REQ/$ZT_HOST_RES are set.
zt_open() {
    if [ -n "${ZT_HOST_REQ:-}" ] && [ -n "${ZT_HOST_RES:-}" ]; then
        _zt_host_call open "{\"uri\":$(zt_json_string "$1")}" >/dev/null
    else
        printf '{"open":%s}\n' "$(zt_json_string "$1")"
    fi
}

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

# The helpers below build the protocol-2 extension fields. Rule for arguments:
# a member that is always a string takes plain text (escaped here), one that is
# always a number takes digits, and one that is JSON — an object, an array or a
# string — takes raw JSON text the script already produced, for example with
# zt_json_string or a literal. The helpers check the member's shape, never the
# JSON text's validity: broken JSON makes the whole response invalid.

# Prints the "apply" object a response or ui update carries to request terminal
# changes; only the parts given appear. colorScheme and extraKeys take the
# data-file JSON text, fontSize an integer in the app's 8..28 range.
#   zt_apply colorScheme='<json>' extraKeys='<json>' fontSize=16
zt_apply() {
    _zt_m=''
    for _zt_arg in "$@"; do
        case $_zt_arg in
            colorScheme=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"colorScheme\":$_zt_v" ;;
            extraKeys=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"extraKeys\":$_zt_v" ;;
            fontSize=*)
                _zt_v=${_zt_arg#*=}
                case $_zt_v in ''|*[!0-9]*) return 1 ;; esac
                [ "$_zt_v" -ge 8 ] && [ "$_zt_v" -le 28 ] || return 1
                _zt_m="$_zt_m,\"fontSize\":$_zt_v" ;;
            *) return 1 ;;
        esac
    done
    printf '{%s}\n' "${_zt_m#,}"
}

# Prints the "environment" object a response or ui update carries to request a
# change to the environment the script ran in; only the parts given appear and
# profile and newProfile never go together. name, profile and loginShell take
# plain text, newProfile the profile spec as raw JSON (the profile store's
# shape: sharedStorage, binds, dns, fakeRoot, isolate, memoryLimitMb,
# cpuLimitPercent, hostname, readOnlyRoot).
#   zt_environment name='New name' profile='profile-id' loginShell='/bin/bash'
#   zt_environment newProfile='{"isolate":true,"memoryLimitMb":2048}'
zt_environment() {
    _zt_m=''
    _zt_has_profile=0
    _zt_has_new=0
    for _zt_arg in "$@"; do
        case $_zt_arg in
            name=*)
                _zt_m="$_zt_m,\"name\":$(zt_json_string "${_zt_arg#*=}")" ;;
            profile=*)
                _zt_has_profile=1
                _zt_m="$_zt_m,\"profile\":$(zt_json_string "${_zt_arg#*=}")" ;;
            newProfile=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_has_new=1
                _zt_m="$_zt_m,\"newProfile\":$_zt_v" ;;
            loginShell=*)
                _zt_m="$_zt_m,\"loginShell\":$(zt_json_string "${_zt_arg#*=}")" ;;
            *) return 1 ;;
        esac
    done
    # The protocol refuses profile and newProfile together; do not emit it.
    [ "$_zt_has_profile" -eq 0 ] || [ "$_zt_has_new" -eq 0 ] || return 1
    printf '{%s}\n' "${_zt_m#,}"
}

# Emits {"ui":{...}} — a page-update event line a resident ui.load/ui.event
# script prints while its page stays open; the page closes it by ending the
# process. Members: values and apply and environment take raw JSON, page and
# message take plain text, close takes nothing (true) or =true/=false.
#   zt_ui_update values='{"title":"Hi"}' message='done'
zt_ui_update() {
    _zt_m=''
    for _zt_arg in "$@"; do
        case $_zt_arg in
            values=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"values\":$_zt_v" ;;
            page=*)
                _zt_m="$_zt_m,\"page\":$(zt_json_string "${_zt_arg#*=}")" ;;
            close)
                _zt_m="$_zt_m,\"close\":true" ;;
            close=true|close=false)
                _zt_m="$_zt_m,\"close\":${_zt_arg#*=}" ;;
            message=*)
                _zt_m="$_zt_m,\"message\":$(zt_json_string "${_zt_arg#*=}")" ;;
            apply=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"apply\":$_zt_v" ;;
            environment=*)
                _zt_v=${_zt_arg#*=}
                [ -n "$_zt_v" ] || return 1
                _zt_m="$_zt_m,\"environment\":$_zt_v" ;;
            *) return 1 ;;
        esac
    done
    printf '{"ui":{%s}}\n' "${_zt_m#,}"
}

# Emits the final {"ok":true,<members>} response; <members> is the response's
# extra fields as raw JSON object content, like '"values":{...},"apply":{...}'.
# It covers the ui.load/ui.event answers and any ok response the dedicated
# helpers do not. An empty or missing argument emits a plain {"ok":true}.
zt_ok_ex() {
    if [ $# -eq 0 ] || [ -z "$1" ]; then
        printf '{"ok":true}\n'
    else
        printf '{"ok":true,%s}\n' "$1"
    fi
}

# Emits the final {"ok":false,<members>} response; <members> is raw JSON object
# content, normally starting with '"error":'. Same shape rule as zt_ok_ex.
zt_fail_ex() {
    if [ $# -eq 0 ] || [ -z "$1" ]; then
        printf '{"ok":false}\n'
    else
        printf '{"ok":false,%s}\n' "$1"
    fi
}

# Emits {"ok":true,"data":<json>} — the data.load answer; $1 is the generated
# data file's content as raw JSON (an object or an array).
zt_data() { printf '{"ok":true,"data":%s}\n' "$1"; }

# Emits {"ok":true,"content":<json>} — the mcp.call answer; $1 is the tool
# result as raw JSON: a JSON string for text, an object or array for structure.
zt_content() { printf '{"ok":true,"content":%s}\n' "$1"; }

# Emits {"ok":true,"checked":<bool>} — the info answer for a toggle menu item;
# the argument is the switch's current state.
zt_checked() {
    case $1 in
        true|false) printf '{"ok":true,"checked":%s}\n' "$1" ;;
        *) return 1 ;;
    esac
}

# Host-call channel helpers (FIFO pairs at $ZT_HOST_REQ and $ZT_HOST_RES).
# Every call writes one JSON line to $ZT_HOST_REQ and waits for the matching
# response id on $ZT_HOST_RES; prints nothing on failure and returns non-zero.
_zt_host_seq=0

_zt_host_call() {
    [ -n "${ZT_HOST_REQ:-}" ] && [ -n "${ZT_HOST_RES:-}" ] || return 1
    _zt_host_seq=$(( _zt_host_seq + 1 ))
    _zt_id="zt-$$-$_zt_host_seq"
    _zt_req="{\"id\":\"$_zt_id\",\"call\":$(zt_json_string "$1"),\"args\":$2}"
    printf '%s\n' "$_zt_req" > "$ZT_HOST_REQ" || return 1
    while IFS= read -r _zt_res; do
        case $_zt_res in
            *"\"id\":\"$_zt_id\""*)
                case $_zt_res in
                    *"\"ok\":true"*)
                        printf '%s\n' "$_zt_res"
                        return 0 ;;
                    *)
                        return 1 ;;
                esac ;;
        esac
    done < "$ZT_HOST_RES"
    return 1
}

# Extracts the string value of JSON key $2 from response line $1 and unescapes
# standard JSON string escapes using POSIX sh only.
_zt_json_str_field() {
    _zt_line=$1
    _zt_key="\"$2\":\""
    case $_zt_line in
        *"$_zt_key"*) _zt_rest=${_zt_line#*"$_zt_key"} ;;
        *) return 1 ;;
    esac
    _zt_out=''
    while [ -n "$_zt_rest" ]; do
        _zt_c=${_zt_rest%"${_zt_rest#?}"}
        _zt_rest=${_zt_rest#?}
        case "$_zt_c" in
            '"')
                printf '%s' "$_zt_out"
                return 0 ;;
            "$_zt_bk")
                [ -n "$_zt_rest" ] || return 1
                _zt_e=${_zt_rest%"${_zt_rest#?}"}
                _zt_rest=${_zt_rest#?}
                case "$_zt_e" in
                    '"') _zt_out="$_zt_out\"" ;;
                    "$_zt_bk") _zt_out="$_zt_out$_zt_bk" ;;
                    '/') _zt_out="$_zt_out/" ;;
                    'n') _zt_out="$_zt_out$_zt_nl" ;;
                    'r') _zt_out="$_zt_out$_zt_cr" ;;
                    't') _zt_out="$_zt_out$_zt_tab" ;;
                    'b') _zt_out="$_zt_out$_zt_bs" ;;
                    'f') _zt_out="$_zt_out$_zt_ff" ;;
                    *) _zt_out="$_zt_out$_zt_e" ;;
                esac ;;
            *) _zt_out="$_zt_out$_zt_c" ;;
        esac
    done
    return 1
}

# Posts a notification via the host channel: zt_notify <title> <body> [id]
zt_notify() {
    _zt_args="{\"title\":$(zt_json_string "$1"),\"body\":$(zt_json_string "$2")"
    if [ $# -ge 3 ] && [ -n "$3" ]; then
        _zt_args="$_zt_args,\"id\":$(zt_json_string "$3")"
    fi
    _zt_args="$_zt_args}"
    _zt_host_call notify "$_zt_args" >/dev/null
}

# Prints the plain-text clipboard content to stdout.
zt_clipboard_get() {
    _zt_res=$(_zt_host_call clipboard.get '{}') || return 1
    _zt_json_str_field "$_zt_res" text
}

# Sets the plain-text clipboard content: zt_clipboard_set <text>
zt_clipboard_set() {
    _zt_host_call clipboard.set "{\"text\":$(zt_json_string "$1")}" >/dev/null
}

# Shares text or a file under $ZT_PLUGIN_DATA:
#   zt_share text=<text> [title=<title>]
#   zt_share path=<path> [title=<title>]
#   zt_share <text_or_existing_path> [title]
zt_share() {
    _zt_text=''
    _zt_path=''
    _zt_title=''
    _zt_has_text=0
    _zt_has_path=0
    case ${1:-} in
        text=*|path=*|title=*)
            for _zt_arg in "$@"; do
                case $_zt_arg in
                    text=*) _zt_has_text=1; _zt_text=${_zt_arg#*=} ;;
                    path=*) _zt_has_path=1; _zt_path=${_zt_arg#*=} ;;
                    title=*) _zt_title=${_zt_arg#*=} ;;
                    *) return 1 ;;
                esac
            done ;;
        *)
            [ $# -ge 1 ] || return 1
            if [ -f "$1" ]; then
                _zt_has_path=1
                _zt_path=$1
            else
                _zt_has_text=1
                _zt_text=$1
            fi
            [ $# -ge 2 ] && _zt_title=$2 ;;
    esac
    if [ "$_zt_has_path" -eq 1 ]; then
        _zt_args="{\"path\":$(zt_json_string "$_zt_path")"
    elif [ "$_zt_has_text" -eq 1 ]; then
        _zt_args="{\"text\":$(zt_json_string "$_zt_text")"
    else
        return 1
    fi
    [ -n "$_zt_title" ] && _zt_args="$_zt_args,\"title\":$(zt_json_string "$_zt_title")"
    _zt_args="$_zt_args}"
    _zt_host_call share "$_zt_args" >/dev/null
}

# Opens the system file picker and prints the guest path inside $ZT_PLUGIN_DATA.
# Returns 1 when the user cancels or the call fails.
zt_pick_file() {
    _zt_res=$(_zt_host_call pick-file '{}') || return 1
    case $_zt_res in
        *'"cancelled":true'*) return 1 ;;
    esac
    _zt_json_str_field "$_zt_res" path
}

# Opens the system "save as" picker for a file under $ZT_PLUGIN_DATA:
#   zt_save_file <path> [name] [mimeType]
# Returns 1 when the user cancels or the call fails.
zt_save_file() {
    [ $# -ge 1 ] && [ -n "$1" ] || return 1
    _zt_args="{\"path\":$(zt_json_string "$1")"
    if [ $# -ge 2 ] && [ -n "$2" ]; then
        _zt_args="$_zt_args,\"name\":$(zt_json_string "$2")"
    fi
    if [ $# -ge 3 ] && [ -n "$3" ]; then
        _zt_args="$_zt_args,\"mimeType\":$(zt_json_string "$3")"
    fi
    _zt_args="$_zt_args}"
    _zt_res=$(_zt_host_call save-file "$_zt_args") || return 1
    case $_zt_res in
        *'"saved":true'*) return 0 ;;
        *) return 1 ;;
    esac
}

# Vibrates the device for <ms> milliseconds (1..60000).
zt_vibrate() {
    case ${1:-} in ''|*[!0-9]*) return 1 ;; esac
    _zt_host_call vibrate "{\"ms\":$1}" >/dev/null
}

# Reads a named plugin secret from the host keystore and prints it to stdout.
zt_secret() {
    [ $# -ge 1 ] && [ -n "$1" ] || return 1
    _zt_res=$(_zt_host_call secret.get "{\"name\":$(zt_json_string "$1")}") || return 1
    _zt_json_str_field "$_zt_res" result
}

# Invokes a public operation exported by a declared dependency plugin:
#   zt_call <plugin_id> <operation_id> [args_json]
# Prints the raw JSON response line on success.
zt_call() {
    [ $# -ge 2 ] || return 1
    _zt_call_args=${3:-'{}'}
    _zt_host_call call "{\"plugin\":$(zt_json_string "$1"),\"operation\":$(zt_json_string "$2"),\"args\":$_zt_call_args}"
}

# Protocol 3 helpers (schema 3 plugins, once mode). The host writes two lines to
# stdin without waiting: "initialize" (id 1) and the call itself (id 2, method in
# $ZT_METHOD), always with the top-level members in the order jsonrpc, id, method,
# params. These helpers lean on that order, so they only read host lines. Replies
# go to stdout; diagnostics belong on stderr. A typical script:
#   . "$ZT_PLUGIN_LIB"; zt3_begin
#   case $(zt3_method) in action/run) zt3_result '{"message":"done"}' ;; esac

# Reads the two host lines, answers "initialize" and keeps the call for the
# accessors below. Returns non-zero when the host closed stdin early.
zt3_begin() {
    IFS= read -r _zt3_init || return 1
    IFS= read -r _zt3_req || return 1
    printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{"protocol":3,"client":{"name":"zt.sh","version":"0.1.0"}}}'
    _zt3_id=${_zt3_req#*'"id":'}
    _zt3_id=${_zt3_id%%,*}
    case $_zt3_req in
        *'"params":'*)
            _zt3_params=${_zt3_req#*'"params":'}
            _zt3_params=${_zt3_params%'}'} ;;
        *) _zt3_params='{}' ;;
    esac
    case $_zt3_init in
        *'"params":'*)
            _zt3_ctx=${_zt3_init#*'"params":'}
            _zt3_ctx=${_zt3_ctx%'}'} ;;
        *) _zt3_ctx='{}' ;;
    esac
}

# Prints the called method (same as $ZT_METHOD), the params object and the
# initialize params (host, environment, limits) as raw JSON.
zt3_method() { printf '%s\n' "${ZT_METHOD:-}"; }
zt3_params() { printf '%s\n' "$_zt3_params"; }
zt3_context() { printf '%s\n' "$_zt3_ctx"; }

# Prints the unescaped string member $1 of the call's params (first match anywhere
# in the object, so use it for flat parameters such as "invocation" or "region").
zt3_param() { _zt_json_str_field "$_zt3_params" "$1"; }

# Answers the call. zt3_result takes the result JSON; zt3_fail reports a failure
# with a sentence for the user (error -32050); zt3_error sends any other code.
zt3_result() { printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "$_zt3_id" "${1:-null}"; }
zt3_error() {
    printf '{"jsonrpc":"2.0","id":%s,"error":{"code":%s,"message":%s}}\n' \
        "$_zt3_id" "$1" "$(zt_json_string "$2")"
}
zt3_fail() { zt3_error -32050 "$1"; }

# Interception outcomes for intercept/before and intercept/after.
zt3_proceed() {
    if [ -n "${1:-}" ]; then
        zt3_result "{\"outcome\":\"proceed\",\"args\":$1}"
    else
        zt3_result '{"outcome":"proceed"}'
    fi
}
zt3_return() { zt3_result "{\"outcome\":\"return\",\"value\":$1}"; }
zt3_cancel() { zt3_result "{\"outcome\":\"cancel\",\"reason\":$(zt_json_string "$1")}"; }

# Notifications for the running call: zt3_progress <0..1>, zt3_status <text>,
# zt3_log <debug|info|warn|error> <message>.
zt3_progress() { printf '{"jsonrpc":"2.0","method":"run/progress","params":{"for":%s,"value":%s}}\n' "$_zt3_id" "$1"; }
zt3_status() { printf '{"jsonrpc":"2.0","method":"run/status","params":{"for":%s,"text":%s}}\n' "$_zt3_id" "$(zt_json_string "$1")"; }
zt3_log() {
    printf '{"jsonrpc":"2.0","method":"log/write","params":{"level":%s,"message":%s}}\n' \
        "$(zt_json_string "$1")" "$(zt_json_string "$2")"
}
