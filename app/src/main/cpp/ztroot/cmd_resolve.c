/*
 * resolve [--root ROOTFS] [--follow] [--exist] PATH
 *
 * Prints the path on the device's filesystem that PATH, as seen from ROOTFS (default "/"),
 * leads to, followed by a NUL. Links in the parent directories are resolved inside ROOTFS;
 * the last component is kept as it is unless --follow. With --exist the final component
 * must exist (ENOENT otherwise). The result is ROOTFS plus the resolved path, so a caller
 * can hand it to a mount guard or to rm-tree.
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

int cmd_resolve(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	int follow = zt_take_flag(&argc, argv, "--follow");
	int must_exist = zt_take_flag(&argc, argv, "--exist");
	struct zt_path where;
	struct stat st;
	char guest[PATH_MAX];
	int rootfd;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot resolve [--root ROOTFS] [--follow] [--exist] PATH\n");
		return 2;
	}
	if (root == NULL)
		root = "/";
	rootfd = zt_root_open(root);
	if (rootfd < 0)
		ztroot_fail("resolve", "open-root", root);
	if (zt_walk(rootfd, argv[1], follow, &where) != 0)
		ztroot_fail("resolve", "resolve", argv[1]);
	if (must_exist && fstatat(where.dirfd, where.name, &st, AT_SYMLINK_NOFOLLOW) != 0)
		ztroot_fail("resolve", "stat", argv[1]);
	if (zt_path_guest(&where, guest, sizeof(guest)) != 0)
		ztroot_fail("resolve", "resolve", argv[1]);
	if (strcmp(root, "/") != 0 && strcmp(guest, "/") != 0)
		printf("%s%s", root, guest);
	else if (strcmp(root, "/") != 0)
		printf("%s", root);
	else
		printf("%s", guest);
	fputc('\0', stdout);
	if (fflush(stdout) != 0)
		ztroot_fail("resolve", "write", "stdout");
	return 0;
}
