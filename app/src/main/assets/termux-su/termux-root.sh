#!/system/bin/sh
# Root side of `su` in a ZeroTermux-Next Termux session (doc/runtime.md, "Runtime engine"),
# run by Android su for the su wrapper:
#   termux-root.sh ENVIRONMENT_DIR WORKING_DIR TERM [-c COMMAND]
# The environment's Termux programs run natively as root, outside PRoot, in a private mount
# namespace where the environment's directories are bind mounted at the com.termux paths
# the packages expect. The namespace, and its mounts, end with its last process.
ENV=$1 CWD=$2 TERMV=$3
shift 3
# MagiskSU hands over the caller's environment, the Termux PATH included.
export PATH=/system/bin:/system/xbin
APP_ID=$(stat -c %u "$ENV") || exit 1
CONTEXT=$(stat -c %C "$ENV") || exit 1

# What root creates in the environment is root:root at SELinux level s0, which the app can
# neither change nor delete. Hand it back before the session, for what root processes left
# after an earlier one ended, and after it. -xdev keeps the walk off anything mounted below.
hand_back() {
	find "$ENV" -xdev \( ! -user "$APP_ID" -o ! -group "$APP_ID" \) \
		-exec chcon -h "$CONTEXT" {} + -exec chown -h "$APP_ID:$APP_ID" {} +
}
# Root processes can outlive the session and write here after the last hand-back; the
# marker tells the app to delete this environment through su (handed back like the rest).
# Created by root, so it is handed back at once rather than only by the walk below.
: > "$ENV/.root-used"
chown "$APP_ID:$APP_ID" "$ENV/.root-used"
chcon "$CONTEXT" "$ENV/.root-used"
hand_back

# Wait for the shell even when the terminal hangs up, so the files are still handed back.
# With MagiskSU's pseudo-terminal this script leads the session, and a hangup signals only
# the session leader: pass it on to the rest of the session, as the kernel would if the
# leader exited, or a job running in the foreground would keep the root shell alive.
# Handlers, unlike ignored signals, are reset in the programs started below.
hang_up() {
	for pid in $(pgrep -s $$); do
		[ "$pid" = $$ ] || kill -HUP "$pid"
	done
}
trap hang_up HUP
trap : INT QUIT TERM
# The shell runs as an asynchronous command because only `wait` lets a trap run before the
# command ends. It keeps the terminal on stdin through fd 4, since an asynchronous command
# otherwise reads /dev/null; without job control it stays in the foreground process group.
exec 4<&0
/system/bin/unshare -m /system/bin/sh -c '
	set -e
	ENV=$1 CWD=$2 TERMV=$3
	shift 3
	T=/data/data/com.termux
	P=$T/files/usr
	# Nothing mounted here may reach the namespace su came from.
	mount -o rslave none /
	# com.termux must appear neither in the real /data/data nor in the app'"'"'s view of
	# it: a new tmpfs covers /data/data here, and every entry this namespace showed there
	# is bound back through a descriptor that keeps the covered directory reachable.
	exec 3</data/data
	entries=$(ls -A /proc/$$/fd/3/)
	mount -t tmpfs -o mode=0751,nosuid,nodev tmpfs /data/data
	for entry in $entries; do
		mkdir /data/data/$entry
		mount -o rbind /proc/$$/fd/3/$entry /data/data/$entry
	done
	exec 3<&-
	mkdir -p $P $T/files/home $T/cache
	mount -o bind "$ENV/usr" $P
	mount -o bind "$ENV/home" $T/files/home
	mount -o bind "$ENV/tcache" $T/cache
	set +e
	# The caller'"'"'s directory, seen through the same paths; home when root cannot reach it.
	cd "$CWD" 2>/dev/null || cd $T/files/home
	SH=$P/bin/bash
	[ -x $SH ] || SH=$P/bin/sh
	if [ "$1" = -c ]; then set -- -c "$2"; else set -- -l; fi
	exec $P/bin/env -i HOME=$T/files/home PREFIX=$P TMPDIR=$P/tmp PATH=$P/bin:/system/bin \
		LANG=en_US.UTF-8 TERM="$TERMV" ANDROID_ROOT=/system ANDROID_DATA=/data SHELL=$SH \
		$SH "$@"
' termux-root "$ENV" "$CWD" "$TERMV" "$@" <&4 4<&- &
shell=$!
exec 4<&-
# A trapped signal ends `wait` early; the shell's own status comes once it has exited.
while :; do
	wait $shell
	status=$?
	kill -0 $shell 2>/dev/null || break
done
hand_back
exit $status
