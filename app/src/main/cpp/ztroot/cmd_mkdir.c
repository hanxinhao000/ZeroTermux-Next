/*
 * mkdir [--root ROOTFS] PATH
 *
 * Creates the directory PATH (as seen from ROOTFS, default "/") with mode 0755. The parent
 * must exist (ENOENT) and PATH must not (EEXIST); a final symlink is not followed, so a
 * dangling link of that name also fails with EEXIST. Prints nothing.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

int cmd_mkdir(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	struct zt_path where;
	int rootfd;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot mkdir [--root ROOTFS] PATH\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("mkdir", "open-root", root != NULL ? root : "/");
	if (zt_walk(rootfd, argv[1], 0, &where) != 0)
		ztroot_fail("mkdir", "resolve", argv[1]);
	if (strcmp(where.name, ".") == 0)
		ztroot_fail_errno("mkdir", "create", argv[1], EEXIST);
	if (mkdirat(where.dirfd, where.name, 0755) != 0)
		ztroot_fail("mkdir", "create", argv[1]);
	return 0;
}
