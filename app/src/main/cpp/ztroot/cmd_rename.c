/*
 * rename [--root ROOTFS] [--guard-source] SOURCE DESTINATION
 *
 * Moves SOURCE to DESTINATION, both as seen from ROOTFS (default "/"); a final symlink is
 * moved as a link. SOURCE must exist (ENOENT), DESTINATION must not (EEXIST) and its parent
 * must. The rename(2) is a single call, so a move to another filesystem fails with EXDEV
 * instead of copying. With --guard-source the mount guard runs on the device path SOURCE
 * resolves to, in this process, before anything is moved. Prints nothing.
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

int cmd_rename(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	int guard = zt_take_flag(&argc, argv, "--guard-source");
	struct zt_path from, to;
	struct stat st;
	int rootfd;

	if (argc != 3) {
		fprintf(stderr, "usage: ztroot rename [--root ROOTFS] [--guard-source] SOURCE DESTINATION\n");
		return 2;
	}
	if (root == NULL)
		root = "/";
	rootfd = zt_root_open(root);
	if (rootfd < 0)
		ztroot_fail("rename", "open-root", root);
	if (zt_walk(rootfd, argv[1], 0, &from) != 0)
		ztroot_fail("rename", "resolve", argv[1]);
	if (strcmp(from.name, ".") == 0)
		ztroot_fail_errno("rename", "check-source", argv[1], EBUSY);
	if (fstatat(from.dirfd, from.name, &st, AT_SYMLINK_NOFOLLOW) != 0)
		ztroot_fail("rename", "stat", argv[1]);
	if (guard) {
		char guest[PATH_MAX], host[PATH_MAX * 2];

		if (zt_path_guest(&from, guest, sizeof(guest)) != 0)
			ztroot_fail("rename", "resolve", argv[1]);
		snprintf(host, sizeof(host), "%s%s", strcmp(root, "/") == 0 ? "" : root, guest);
		ztroot_guard("rename", host);
	}
	if (zt_walk(rootfd, argv[2], 0, &to) != 0)
		ztroot_fail("rename", "resolve", argv[2]);
	if (strcmp(to.name, ".") == 0)
		ztroot_fail_errno("rename", "check-destination", argv[2], EEXIST);
	if (fstatat(to.dirfd, to.name, &st, AT_SYMLINK_NOFOLLOW) == 0)
		ztroot_fail_errno("rename", "check-destination", argv[2], EEXIST);
	if (errno != ENOENT)
		ztroot_fail("rename", "check-destination", argv[2]);
	if (renameat(from.dirfd, from.name, to.dirfd, to.name) != 0)
		ztroot_fail("rename", "rename", argv[1]);
	return 0;
}
