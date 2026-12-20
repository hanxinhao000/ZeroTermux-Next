/*
 * size BASE ROOT...
 *
 * The bytes a tar stream of the ROOTs (relative to BASE) takes: a 512-byte header per entry
 * and the contents of regular files rounded up to 512. Links are not followed, nothing is
 * left out at a mount (the callers run it behind `--guard`), and an entry that disappears
 * while the walk runs, as in the app's live data, is not an error. Measured from st_size
 * and not from the blocks `du` counts, which also hold the filesystem's rounding.
 *
 * Standard output: `SIZE <bytes>` once.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <ftw.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ztroot.h"

#define COMMAND "size"
#define BLOCK 512ULL

static unsigned long long total;
static unsigned long long entries;

static int visit(const char *path, const struct stat *st, int flag, struct FTW *where)
{
	(void)where;
	if (flag == FTW_NS)
		return 0;
	if (flag == FTW_DNR)
		ztroot_fail_errno(COMMAND, "read-directory", path, EACCES);
	total += BLOCK;
	if (S_ISREG(st->st_mode))
		total += ((unsigned long long)st->st_size + BLOCK - 1) / BLOCK * BLOCK;
	entries++;
	ztroot_progress(entries, 0, 0);
	return 0;
}

int cmd_size(int argc, char **argv)
{
	if (argc < 2 || argv[1][0] != '/') {
		fprintf(stderr, "usage: ztroot size BASE ROOT...\n");
		return 2;
	}
	total = 0;
	entries = 0;
	if (chdir(argv[1]) != 0)
		ztroot_fail(COMMAND, "enter", argv[1]);
	for (int i = 2; i < argc; i++) {
		if (ztroot_walk_physical(argv[i], visit) != 0 && errno != ENOENT)
			ztroot_fail(COMMAND, "walk", argv[i]);
	}
	ztroot_progress(entries, 0, 1);
	printf("SIZE %llu\n", total);
	return fflush(stdout) == 0 ? 0 : 1;
}
