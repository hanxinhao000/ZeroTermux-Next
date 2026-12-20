/*
 * guard DIRECTORY...
 *
 * Exits 0 when the process's mount table has no mount at or under any DIRECTORY (or an
 * alias spelling of it, ztroot_mount_matches), and fails with step=mounts errno=EBUSY
 * otherwise. Prints nothing. The same check runs before every subcommand given
 * `--guard DIRECTORY`; this subcommand is for callers that only want the verdict.
 */
#include <stdio.h>

#include "ztroot.h"

int cmd_guard(int argc, char **argv)
{
	if (argc < 2) {
		fprintf(stderr, "usage: ztroot guard DIRECTORY...\n");
		return 2;
	}
	for (int i = 1; i < argc; i++)
		ztroot_guard("guard", argv[i]);
	return 0;
}
