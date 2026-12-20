/*
 * rm-tree PATH...
 *
 * Removes each absolute PATH and everything below it, as root, without ever following a
 * symlink (a link is unlinked, never entered) and without leaving the filesystem the PATH
 * lives on: a directory on another device (a mount a killed session left) fails with
 * step=cross-device errno=EXDEV instead of being emptied, because a recursive delete that
 * follows a bind mount has destroyed internal storage before. A bind mount of the same
 * filesystem keeps its device number, so a directory that is the root of a mount in the
 * process's mount table is refused as well (step=mount-point errno=EBUSY), before anything
 * inside it is touched. Pair it with `--guard DIR`
 * so the mount check and the delete share one process.
 *
 * Immutable and append-only bits (the guest's root can set them on anything, and ruri sets
 * them on .rurienv) are cleared with ioctl before each removal. A PATH that does not exist
 * counts as removed, so a retry after a partial run converges. Directory entries that
 * vanish meanwhile are tolerated for the same reason; any other failure ends the job.
 *
 * Standard output: `REMOVED <entries>` once. Standard error: PROGRESS <entries removed> 0.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ztroot.h"

#define MAX_DEPTH 512

static unsigned long long removed;

static void extend(char *path, size_t length, const char *name, size_t *extended)
{
	size_t name_length = strlen(name);

	if (length + name_length + 2 > PATH_MAX)
		ztroot_fail_errno("rm-tree", "build-path", path, ENAMETOOLONG);
	path[length] = '/';
	memcpy(path + length + 1, name, name_length + 1);
	*extended = length + 1 + name_length;
}

static void remove_children(int fd, char *path, size_t length, dev_t device, int depth);

static void remove_entry(int parent, const char *name, char *path, size_t length, dev_t device, int depth)
{
	struct stat st;

	if (fstatat(parent, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
		if (errno == ENOENT)
			return;
		ztroot_fail("rm-tree", "stat", path);
	}
	if (S_ISDIR(st.st_mode)) {
		struct stat opened;
		int fd;

		if (st.st_dev != device)
			ztroot_fail_errno("rm-tree", "cross-device", path, EXDEV);
		if (depth >= MAX_DEPTH)
			ztroot_fail_errno("rm-tree", "depth", path, ENAMETOOLONG);
		if (ztroot_clear_immutable(parent, name) != 0) {
			if (errno == ENOENT)
				return;
			ztroot_fail("rm-tree", "clear-immutable", path);
		}
		fd = openat(parent, name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
		if (fd < 0) {
			if (errno == ENOENT)
				return;
			ztroot_fail("rm-tree", "open", path);
		}
		/* The directory could have been swapped for another between the stat and the open. */
		if (fstat(fd, &opened) != 0 || opened.st_dev != st.st_dev || opened.st_ino != st.st_ino)
			ztroot_fail_errno("rm-tree", "open", path, ESTALE);
		if (ztroot_fd_is_mount_point("rm-tree", fd))
			ztroot_fail_errno("rm-tree", "mount-point", path, EBUSY);
		remove_children(fd, path, length, device, depth + 1);
		if (unlinkat(parent, name, AT_REMOVEDIR) != 0 && errno != ENOENT)
			ztroot_fail("rm-tree", "rmdir", path);
	} else {
		if (ztroot_clear_immutable(parent, name) != 0 && errno != ENOENT)
			ztroot_fail("rm-tree", "clear-immutable", path);
		if (unlinkat(parent, name, 0) != 0 && errno != ENOENT)
			ztroot_fail("rm-tree", "unlink", path);
	}
	removed++;
	ztroot_progress(removed, 0, 0);
}

/* Empties the directory [fd] (owned and closed here) one pass after another until none is left. */
static void remove_children(int fd, char *path, size_t length, dev_t device, int depth)
{
	DIR *dir = fdopendir(fd);
	int found;

	if (dir == NULL)
		ztroot_fail("rm-tree", "open", path);
	do {
		struct dirent *entry;

		found = 0;
		rewinddir(dir);
		while ((entry = readdir(dir)) != NULL) {
			size_t child_length;

			if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0)
				continue;
			found = 1;
			extend(path, length, entry->d_name, &child_length);
			remove_entry(dirfd(dir), entry->d_name, path, child_length, device, depth);
			path[length] = '\0';
		}
	} while (found);
	closedir(dir);
}

int cmd_rm_tree(int argc, char **argv)
{
	if (argc < 2) {
		fprintf(stderr, "usage: ztroot rm-tree PATH...\n");
		return 2;
	}
	for (int i = 1; i < argc; i++) {
		char path[PATH_MAX];
		size_t length = strlen(argv[i]);
		struct stat st;

		if (argv[i][0] != '/' || length >= PATH_MAX)
			ztroot_fail_errno("rm-tree", "check-path", argv[i], argv[i][0] != '/' ? EINVAL : ENAMETOOLONG);
		memcpy(path, argv[i], length + 1);
		while (length > 1 && path[length - 1] == '/')
			path[--length] = '\0';
		if (strcmp(path, "/") == 0)
			ztroot_fail_errno("rm-tree", "check-path", argv[i], EINVAL);
		if (lstat(path, &st) != 0) {
			if (errno == ENOENT)
				continue;
			ztroot_fail("rm-tree", "stat", path);
		}
		if (S_ISDIR(st.st_mode)) {
			struct stat opened;
			int fd;

			if (ztroot_clear_immutable(AT_FDCWD, path) != 0)
				ztroot_fail("rm-tree", "clear-immutable", path);
			fd = open(path, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
			if (fd < 0)
				ztroot_fail("rm-tree", "open", path);
			if (fstat(fd, &opened) != 0 || opened.st_dev != st.st_dev || opened.st_ino != st.st_ino)
				ztroot_fail_errno("rm-tree", "open", path, ESTALE);
			if (ztroot_fd_is_mount_point("rm-tree", fd))
				ztroot_fail_errno("rm-tree", "mount-point", path, EBUSY);
			remove_children(fd, path, length, st.st_dev, 1);
			if (rmdir(path) != 0 && errno != ENOENT)
				ztroot_fail("rm-tree", "rmdir", path);
		} else {
			if (ztroot_clear_immutable(AT_FDCWD, path) != 0)
				ztroot_fail("rm-tree", "clear-immutable", path);
			if (unlink(path) != 0 && errno != ENOENT)
				ztroot_fail("rm-tree", "unlink", path);
		}
		removed++;
	}
	ztroot_progress(removed, 0, 1);
	printf("REMOVED %llu\n", removed);
	return 0;
}
