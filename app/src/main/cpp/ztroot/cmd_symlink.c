/*
 * symlink [--root ROOTFS] TARGET PATH
 *
 * Creates the symbolic link PATH (as seen from ROOTFS, default "/") holding TARGET exactly
 * as given. The parent must exist (ENOENT) and PATH must not (EEXIST). Prints nothing.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

int cmd_symlink(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	struct zt_path where;
	int rootfd;

	if (argc != 3) {
		fprintf(stderr, "usage: ztroot symlink [--root ROOTFS] TARGET PATH\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("symlink", "open-root", root != NULL ? root : "/");
	if (zt_walk(rootfd, argv[2], 0, &where) != 0)
		ztroot_fail("symlink", "resolve", argv[2]);
	if (strcmp(where.name, ".") == 0)
		ztroot_fail_errno("symlink", "create", argv[2], EEXIST);
	if (symlinkat(argv[1], where.dirfd, where.name) != 0)
		ztroot_fail("symlink", "create", argv[2]);
	return 0;
}
