/*
 * read [--root ROOTFS] PATH
 *
 * Copies the file PATH (as seen from ROOTFS, default "/"; a final symlink is followed) to
 * standard output byte for byte. A directory fails with EISDIR, a missing file with ENOENT.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

int cmd_read(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	struct zt_path where;
	struct stat st;
	char chunk[65536];
	int rootfd, fd;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot read [--root ROOTFS] PATH\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("read", "open-root", root != NULL ? root : "/");
	if (zt_walk(rootfd, argv[1], 1, &where) != 0)
		ztroot_fail("read", "resolve", argv[1]);
	fd = openat(where.dirfd, where.name, O_RDONLY | O_NOFOLLOW | O_NOCTTY | O_CLOEXEC);
	if (fd < 0)
		ztroot_fail("read", "open", argv[1]);
	if (fstat(fd, &st) != 0)
		ztroot_fail("read", "stat", argv[1]);
	if (S_ISDIR(st.st_mode))
		ztroot_fail_errno("read", "open", argv[1], EISDIR);
	for (;;) {
		ssize_t count = read(fd, chunk, sizeof(chunk));
		ssize_t done = 0;

		if (count < 0) {
			if (errno == EINTR)
				continue;
			ztroot_fail("read", "read", argv[1]);
		}
		if (count == 0)
			break;
		while (done < count) {
			ssize_t put = write(STDOUT_FILENO, chunk + done, (size_t)(count - done));

			if (put < 0) {
				if (errno == EINTR)
					continue;
				ztroot_fail("read", "write", "stdout");
			}
			done += put;
		}
	}
	return 0;
}
