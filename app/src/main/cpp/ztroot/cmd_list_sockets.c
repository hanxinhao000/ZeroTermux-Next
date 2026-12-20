/*
 * list-sockets OUTPUT BASE [ROOT...]
 *
 * Finds the unix sockets below the ROOTs (relative to BASE; links are not followed). tar
 * cannot store a socket and toybox's dies on one, so the callers leave them out with
 * `tar -X OUTPUT`: OUTPUT gets one exclusion pattern per socket, its path with the
 * fnmatch characters (* ? [ ] \) escaped by a backslash so that a socket named like a glob
 * cannot exclude other files. OUTPUT is created empty when there are none.
 *
 * Standard output: `SOCKET <path>` per socket, which the callers send to their log. A
 * directory that cannot be read fails the job, so that a socket is never packed unseen;
 * an entry that disappears while the walk runs, as in the app's live data, is skipped.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <ftw.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ztroot.h"

#define COMMAND "list-sockets"

static FILE *output;
static const char *output_path;

static int visit(const char *path, const struct stat *st, int flag, struct FTW *where)
{
	(void)where;
	if (flag == FTW_NS)
		return 0;
	if (flag == FTW_DNR)
		ztroot_fail_errno(COMMAND, "read-directory", path, EACCES);
	if (!S_ISSOCK(st->st_mode))
		return 0;
	for (const char *c = path; *c != '\0'; c++) {
		if (strchr("*?[]\\", *c) != NULL)
			fputc('\\', output);
		fputc(*c, output);
	}
	if (fputc('\n', output) == EOF)
		ztroot_fail(COMMAND, "write", output_path);
	printf("SOCKET %s\n", path);
	return 0;
}

int cmd_list_sockets(int argc, char **argv)
{
	if (argc < 3 || argv[2][0] != '/') {
		fprintf(stderr, "usage: ztroot list-sockets OUTPUT BASE [ROOT...]\n");
		return 2;
	}
	output_path = argv[1];
	output = fopen(output_path, "w");
	if (output == NULL)
		ztroot_fail(COMMAND, "create", output_path);
	if (chdir(argv[2]) != 0)
		ztroot_fail(COMMAND, "enter", argv[2]);
	for (int i = 3; i < argc; i++) {
		if (ztroot_walk_physical(argv[i], visit) != 0 && errno != ENOENT)
			ztroot_fail(COMMAND, "walk", argv[i]);
	}
	if (fclose(output) != 0)
		ztroot_fail(COMMAND, "write", output_path);
	return fflush(stdout) == 0 ? 0 : 1;
}
