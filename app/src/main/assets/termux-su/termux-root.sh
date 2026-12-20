#!/system/bin/sh
# Root side of `su` in a ZeroTermux-Next Termux session (doc/runtime.md, "Runtime engine"),
# run by Android su for the su wrapper with the caller's environment:
#   termux-root.sh ENVIRONMENT_DIR WORKING_DIR SU [ARGUMENT...]
# Mounts the environment's directories at the com.termux paths in a private mount namespace,
# then runs SU there with the caller's arguments, so the root shell, its PATH, HOME and
# options are Android su's own, as in Termux. The namespace, and its mounts, end with its
# last process.
ENV=$1
# Root can leave files in the environment that the app cannot delete; the marker tells the
# app to delete this environment through su.
: > "$ENV/.root-used" || exit 1
exec /system/bin/unshare -m /system/bin/sh -c '
	set -e
	ENV=$1 CWD=$2 SU=$3
	shift 3
	T=/data/data/com.termux
	# Nothing mounted here may reach the namespace su came from.
	/system/bin/mount -o rslave none /
	# com.termux must appear neither in the real /data/data nor in the app'"'"'s view of
	# it: a new tmpfs covers /data/data here, and every entry this namespace showed there
	# is bound back through a descriptor that keeps the covered directory reachable.
	exec 3</data/data
	entries=$(/system/bin/ls -A /proc/$$/fd/3/)
	/system/bin/mount -t tmpfs -o mode=0751,nosuid,nodev tmpfs /data/data
	for entry in $entries; do
		/system/bin/mkdir /data/data/$entry
		/system/bin/mount -o rbind /proc/$$/fd/3/$entry /data/data/$entry
	done
	exec 3<&-
	/system/bin/mkdir -p $T/files/usr $T/files/home $T/cache
	/system/bin/mount -o bind "$ENV/usr" $T/files/usr
	/system/bin/mount -o bind "$ENV/home" $T/files/home
	/system/bin/mount -o bind "$ENV/tcache" $T/cache
	set +e
	# The caller'"'"'s directory under the com.termux paths, where su starts the shell, as in
	# Termux. A directory only PRoot shows is left as the host directory it already is.
	cd "$CWD" 2>/dev/null
	# What the su wrapper gave the first su; su itself appends to PATH.
	PATH=/debug_ramdisk:/sbin:/sbin/su:/su/bin:/su/xbin:/system/bin:/system/xbin
	exec "$SU" "$@"
' termux-root "$@"
