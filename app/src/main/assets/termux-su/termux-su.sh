#!/system/bin/sh
# `su` in a ZeroTermux-Next Termux session (doc/runtime.md, "Runtime engine"). The su of the
# environment is termux-tools' own file; PRoot, when it sees that su run the Android su, runs
# this script under /system/bin/sh instead (the PROOT_SU_LAUNCHER patch):
#   termux-su.sh SU ENVIRONMENT_DIR PTY ROOT_PROGRAM [ARGUMENT...]
# SU is the Android su termux-tools chose, PTY is -i when it is MagiskSU, ROOT_PROGRAM is the
# app's libztroot.so, ARGUMENT... is what the caller gave su. In Termux /data/data/com.termux
# is a real directory; here only PRoot shows it, and root runs outside PRoot. So this runs the
# Android su with `ROOT_PROGRAM nsexec`, which mounts the environment at the com.termux paths in a
# private mount namespace and runs the same Android su again with the caller's arguments and
# environment.
# Every subprocess costs a full PRoot round trip, so this script uses shell builtins only.

p=$1
ENV=$2
pty=$3
android_pty=$3
root_program=$4
shift 4

# Android su takes one command string for -c, the only form every manager shares, so each
# argument is single-quoted into it.
root_command=exec
quote() {
	rest=$1
	quoted=
	while :; do
		case $rest in
			*\'*)
				quoted="$quoted${rest%%\'*}'\\''"
				rest=${rest#*\'}
				;;
			*) break ;;
		esac
	done
	root_command="$root_command '$quoted$rest'"
}

quote "$root_program"
quote nsexec
quote "$ENV"
quote "$PWD"
quote "$PATH"
quote "$p"
# MagiskSU gives the root shell a pseudo-terminal of its own when the call has no -c or has -i.
# The second su runs outside the caller's terminal session, so a window size change, which the
# kernel signals to the terminal's foreground job, would reach only the first su. With -i the
# first su relays the terminal through a pseudo-terminal the second su is in the foreground of.
# A -c call without -i keeps the caller's terminal, as in Termux.
interactive=
for argument in "$@"; do
	quote "$argument"
	case $argument in
		-c) pty=${interactive:+$pty} ;;
		-i|--interactive) interactive=1 pty=$android_pty ;;
	esac
done
[ -t 0 ] || pty=
# -p keeps this environment for ROOT_PROGRAM, which hands it to the second su, with the PATH
# termux-tools gave the su (passed on because su changes it for its shell).
exec "$p" $pty -p -c "$root_command"
