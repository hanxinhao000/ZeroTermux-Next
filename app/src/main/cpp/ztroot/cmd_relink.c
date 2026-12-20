/*
 * relink LIST
 *
 * Turns link2symlink groups back into real hard links, as root: the one place link(2) is
 * permitted under /data (doc/runtime.md). LIST is a sequence of NUL-terminated fields, an
 * operation letter followed by its absolute path arguments:
 *
 *     L \0 BACKING \0 MEMBER \0     MEMBER becomes a hard link to BACKING, replacing
 *                                   whatever is there (the symlink PRoot wrote)
 *     R \0 PATH \0                  PATH is removed; it already being gone is fine
 *
 * The operations run in order, the app having ordered them so a kill in the middle is
 * repaired by the next scan. A link replaces its member atomically (link to a temporary
 * name beside it, then rename over it), so a member never disappears. A BACKING that does
 * not exist fails the job: that is the one state a rerun must not paper over. Running the
 * same list twice therefore succeeds only if the first run did not get past its links.
 *
 * Standard output: `RELINKED <links> <removals>` once. Standard error: PROGRESS.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "ztroot.h"

#define SUFFIX ".ztroot-link"

static const char *take(char **cursor, char *end, const char *list)
{
	char *start = *cursor;
	char *stop = start < end ? memchr(start, '\0', (size_t)(end - start)) : NULL;

	if (stop == NULL)
		ztroot_fail_errno("relink", "parse-list", list, EINVAL);
	*cursor = stop + 1;
	if (start[0] != '/')
		ztroot_fail_errno("relink", "check-path", start, EINVAL);
	return start;
}

int cmd_relink(int argc, char **argv)
{
	size_t length;
	char *data, *cursor, *end;
	unsigned long long links = 0, removals = 0, done = 0;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot relink LIST\n");
		return 2;
	}
	data = ztroot_read_file("relink", argv[1], &length);
	cursor = data;
	end = data + length;
	while (cursor < end) {
		char operation = cursor[0];

		if (cursor[1] != '\0' || (operation != 'L' && operation != 'R'))
			ztroot_fail_errno("relink", "parse-list", argv[1], EINVAL);
		cursor += 2;
		if (operation == 'L') {
			const char *backing = take(&cursor, end, argv[1]);
			const char *member = take(&cursor, end, argv[1]);
			char temporary[PATH_MAX];

			if (strlen(member) + sizeof(SUFFIX) > sizeof(temporary))
				ztroot_fail_errno("relink", "build-path", member, ENAMETOOLONG);
			snprintf(temporary, sizeof(temporary), "%s%s", member, SUFFIX);
			if (unlink(temporary) != 0 && errno != ENOENT)
				ztroot_fail("relink", "unlink", temporary);
			if (link(backing, temporary) != 0)
				ztroot_fail("relink", "link", backing);
			if (rename(temporary, member) != 0) {
				int saved = errno;

				unlink(temporary);
				ztroot_fail_errno("relink", "rename", member, saved);
			}
			/* rename() does nothing when both names already are the same inode. */
			if (unlink(temporary) != 0 && errno != ENOENT)
				ztroot_fail("relink", "unlink", temporary);
			links++;
		} else {
			const char *path = take(&cursor, end, argv[1]);

			if (unlink(path) != 0 && errno != ENOENT)
				ztroot_fail("relink", "unlink", path);
			removals++;
		}
		ztroot_progress(++done, 0, 0);
	}
	ztroot_progress(done, 0, 1);
	printf("RELINKED %llu %llu\n", links, removals);
	free(data);
	return 0;
}
