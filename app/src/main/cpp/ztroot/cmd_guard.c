/*
 * guard [DIRECTORY...] [--absent PATH]...
 *
 * Exits 0 when the process's mount table has no mount at or under any DIRECTORY (or an
 * alias spelling of it, ztroot_mount_matches) and no PATH exists, and fails otherwise:
 * step=mounts errno=EBUSY for a mount, step=exists errno=EEXIST for a PATH (ruri's
 * tracking file still being there means `ruri -U` never ran). Prints nothing. The mount
 * check also runs before every subcommand given `--guard DIRECTORY`; this subcommand is for
 * callers that only want the verdict.
 */
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>

#include "ztroot.h"

int cmd_guard(int argc, char **argv)
{
	if (argc < 2) {
		fprintf(stderr, "usage: ztroot guard [DIRECTORY...] [--absent PATH]...\n");
		return 2;
	}
	for (int i = 1; i < argc; i++) {
		if (strcmp(argv[i], "--absent") == 0) {
			struct stat st;

			if (i + 1 >= argc) {
				fprintf(stderr, "usage: ztroot guard [DIRECTORY...] [--absent PATH]...\n");
				return 2;
			}
			i++;
			if (lstat(argv[i], &st) == 0)
				ztroot_fail_errno("guard", "exists", argv[i], EEXIST);
			if (errno != ENOENT)
				ztroot_fail("guard", "stat", argv[i]);
		} else {
			ztroot_guard("guard", argv[i]);
		}
	}
	return 0;
}
