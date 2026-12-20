#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <ftw.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <unistd.h>

#ifdef __linux__
#include <linux/fs.h>
#endif

#include "ztroot.h"

int ztroot_clear_immutable_fd(int fd)
{
#ifdef __linux__
	int flags;

	if (ioctl(fd, FS_IOC_GETFLAGS, &flags) != 0) {
		/* Filesystems without chattr flags (fuse, vfat, tmpfs) have nothing to clear. */
		return (errno == ENOTTY || errno == EOPNOTSUPP || errno == EINVAL || errno == ENOSYS) ? 0 : -1;
	}
	if ((flags & (FS_IMMUTABLE_FL | FS_APPEND_FL)) != 0) {
		flags &= ~(FS_IMMUTABLE_FL | FS_APPEND_FL);
		if (ioctl(fd, FS_IOC_SETFLAGS, &flags) != 0)
			return -1;
	}
#else
	(void)fd;
#endif
	return 0;
}

char *ztroot_read_file(const char *command, const char *path, size_t *length)
{
	FILE *file = fopen(path, "rb");
	size_t capacity = 4096, used = 0;
	char *data;

	if (file == NULL)
		ztroot_fail(command, "open-list", path);
	data = malloc(capacity);
	if (data == NULL)
		ztroot_fail(command, "allocate", path);
	for (;;) {
		size_t got = fread(data + used, 1, capacity - used - 1, file);

		used += got;
		if (used + 1 < capacity)
			break;
		capacity *= 2;
		data = realloc(data, capacity);
		if (data == NULL)
			ztroot_fail(command, "allocate", path);
	}
	if (ferror(file))
		ztroot_fail(command, "read-list", path);
	fclose(file);
	data[used] = '\0';
	*length = used;
	return data;
}

int ztroot_walk_physical(const char *root,
			 int (*visit)(const char *, const struct stat *, int, struct FTW *))
{
	struct stat st;

	if (lstat(root, &st) != 0)
		return -1;
	if (!S_ISDIR(st.st_mode)) {
		struct FTW where = { 0, 0 };

		return visit(root, &st, FTW_F, &where);
	}
	return nftw(root, visit, 64, FTW_PHYS);
}
