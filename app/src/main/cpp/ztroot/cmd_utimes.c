/*
 * utimes BASE LIST
 *
 * Sets the access and modification time of entries below BASE, a symbolic link itself and
 * not what it points at (utimensat with AT_SYMLINK_NOFOLLOW; neither Java nor the device's
 * toybox touch -h can be relied on for it). LIST is a file (`/dev/stdin` for standard input)
 * of records, each NUL-terminated:
 *
 *     SECONDS \0 PATH \0
 *
 * SECONDS is a decimal Unix time; PATH is relative to BASE. A record is applied the way
 * the other subcommands walk a path: directories on the way are opened with O_NOFOLLOW
 * below BASE, so a link in the tree cannot lead the change outside it.
 *
 * Standard output: `UTIMES <records>` once. Standard error: PROGRESS.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

#define COMMAND "utimes"

static char *take(char **cursor, char *end, const char *list)
{
	char *start = *cursor;
	char *stop = start < end ? memchr(start, '\0', (size_t)(end - start)) : NULL;

	if (stop == NULL)
		ztroot_fail_errno(COMMAND, "parse-list", list, EINVAL);
	*cursor = stop + 1;
	return start;
}

int cmd_utimes(int argc, char **argv)
{
	size_t length;
	char *data, *cursor, *end;
	unsigned long long done = 0;
	int rootfd;

	if (argc != 3 || argv[1][0] != '/') {
		fprintf(stderr, "usage: ztroot utimes BASE LIST\n");
		return 2;
	}
	rootfd = zt_root_open(argv[1]);
	if (rootfd < 0)
		ztroot_fail(COMMAND, "open-base", argv[1]);
	data = ztroot_read_file(COMMAND, argv[2], &length);
	cursor = data;
	end = data + length;
	while (cursor < end) {
		char *seconds = take(&cursor, end, argv[2]);
		char *relative = take(&cursor, end, argv[2]);
		char *stop;
		long long value;
		char absolute[PATH_MAX];
		struct timespec times[2];
		struct zt_path where;

		errno = 0;
		value = strtoll(seconds, &stop, 10);
		if (stop == seconds || *stop != '\0' || errno != 0)
			ztroot_fail_errno(COMMAND, "parse-time", seconds, EINVAL);
		if (relative[0] == '\0' || relative[0] == '/')
			ztroot_fail_errno(COMMAND, "check-path", relative, EINVAL);
		if (snprintf(absolute, sizeof(absolute), "/%s", relative) >= (int)sizeof(absolute))
			ztroot_fail_errno(COMMAND, "check-path", relative, ENAMETOOLONG);
		times[0].tv_sec = times[1].tv_sec = (time_t)value;
		times[0].tv_nsec = times[1].tv_nsec = 0;
		if (zt_walk(rootfd, absolute, 0, &where) != 0)
			ztroot_fail(COMMAND, "resolve", relative);
		if (utimensat(where.dirfd, where.name, times, AT_SYMLINK_NOFOLLOW) != 0)
			ztroot_fail(COMMAND, "set-time", relative);
		zt_path_close(&where);
		done++;
		ztroot_progress(done, 0, 0);
	}
	free(data);
	close(rootfd);
	ztroot_progress(done, 0, 1);
	printf("UTIMES %llu\n", done);
	return fflush(stdout) == 0 ? 0 : 1;
}
