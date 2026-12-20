/*
 * ls [--root ROOTFS] DIRECTORY
 *
 * Lists DIRECTORY, a path as seen from ROOTFS (default "/", the device's own root), with
 * symlinks resolved inside ROOTFS (fsutil.h). Output, all fields NUL-terminated:
 *
 *     <contents of the mount table>
 *     then per entry, sorted by name, without "." and "..":
 *       <meta> <name>
 *       and for a symlink also: <exact link target> <"1" if it leads to a directory, else "0">
 *
 * <meta> is `<st_mode in hex>|<size>|<mtime in seconds>` of the entry itself. An entry that
 * disappears while listing is skipped. A DIRECTORY that is missing or no directory fails
 * with ENOENT or ENOTDIR.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

static int compare_names(const void *a, const void *b)
{
	return strcmp(*(char *const *)a, *(char *const *)b);
}

int cmd_ls(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	struct zt_path where;
	char **names = NULL;
	size_t count = 0, capacity = 0;
	int rootfd, fd;
	DIR *directory;
	struct dirent *entry;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot ls [--root ROOTFS] DIRECTORY\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("ls", "open-root", root != NULL ? root : "/");
	if (zt_walk(rootfd, argv[1], 1, &where) != 0)
		ztroot_fail("ls", "resolve", argv[1]);
	fd = openat(where.dirfd, where.name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
	if (fd < 0)
		ztroot_fail("ls", "open", argv[1]);
	directory = fdopendir(fd);
	if (directory == NULL)
		ztroot_fail("ls", "open", argv[1]);
	while ((entry = readdir(directory)) != NULL) {
		if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0)
			continue;
		if (count == capacity) {
			capacity = capacity == 0 ? 64 : capacity * 2;
			names = realloc(names, capacity * sizeof(*names));
			if (names == NULL)
				ztroot_fail("ls", "allocate", argv[1]);
		}
		names[count] = strdup(entry->d_name);
		if (names[count] == NULL)
			ztroot_fail("ls", "allocate", argv[1]);
		count++;
	}
	qsort(names, count, sizeof(*names), compare_names);

	{
		char directory_guest[PATH_MAX];

		if (zt_path_guest(&where, directory_guest, sizeof(directory_guest)) != 0)
			ztroot_fail("ls", "resolve", argv[1]);
		zt_print_mounts("ls");
		for (size_t i = 0; i < count; i++) {
			struct stat st;
			char child[PATH_MAX];

			if (fstatat(fd, names[i], &st, AT_SYMLINK_NOFOLLOW) != 0)
				continue;
			zt_print_meta(&st);
			fwrite(names[i], 1, strlen(names[i]), stdout);
			fputc('\0', stdout);
			if (S_ISLNK(st.st_mode)) {
				int written = strcmp(directory_guest, "/") == 0 ?
					snprintf(child, sizeof(child), "/%s", names[i]) :
					snprintf(child, sizeof(child), "%s/%s", directory_guest, names[i]);

				if (written < 0 || (size_t)written >= sizeof(child))
					ztroot_fail_errno("ls", "resolve", names[i], ENAMETOOLONG);
				zt_print_link("ls", rootfd, fd, names[i], child);
			}
		}
	}
	if (fflush(stdout) != 0)
		ztroot_fail("ls", "write", "stdout");
	return 0;
}
