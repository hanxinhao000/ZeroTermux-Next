/*
 * stat [--root ROOTFS] PATH
 *
 * Describes PATH itself (a final symlink is not followed), a path as seen from ROOTFS
 * (default "/"). Output, all fields NUL-terminated:
 *
 *     <contents of the mount table>
 *     <meta>                                  only when PATH exists
 *     <exact link target> <"1" or "0">        only when PATH is a symlink, as for ls
 *
 * <meta> is `<st_mode in hex>|<size>|<mtime in seconds>`. A PATH that does not exist, or
 * whose parents do not (ENOENT, ENOTDIR, ELOOP while resolving), exits 0 with the mount
 * table only; any other failure is an error line.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

int cmd_stat(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	struct zt_path where;
	struct stat st;
	char guest[PATH_MAX];
	int rootfd;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot stat [--root ROOTFS] PATH\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("stat", "open-root", root != NULL ? root : "/");
	zt_print_mounts("stat");
	if (zt_walk(rootfd, argv[1], 0, &where) != 0) {
		if (errno == ENOENT || errno == ENOTDIR || errno == ELOOP)
			return fflush(stdout) == 0 ? 0 : 1;
		ztroot_fail("stat", "resolve", argv[1]);
	}
	if (fstatat(where.dirfd, where.name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
		if (errno == ENOENT || errno == ENOTDIR)
			return fflush(stdout) == 0 ? 0 : 1;
		ztroot_fail("stat", "stat", argv[1]);
	}
	zt_print_meta(&st);
	if (S_ISLNK(st.st_mode)) {
		if (zt_path_guest(&where, guest, sizeof(guest)) != 0)
			ztroot_fail("stat", "resolve", argv[1]);
		zt_print_link("stat", rootfd, where.dirfd, where.name, guest);
	}
	if (fflush(stdout) != 0)
		ztroot_fail("stat", "write", "stdout");
	return 0;
}
