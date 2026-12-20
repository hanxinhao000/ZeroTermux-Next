#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "ztroot.h"

/* The subcommands: add a row here and a cmd_<name>.c for a new job. */
static const struct {
	const char *name;
	int (*run)(int argc, char **argv);
} COMMANDS[] = {
	{ "guard", cmd_guard },
	{ "rm-tree", cmd_rm_tree },
	{ "recover", cmd_recover },
	{ "chown-tree", cmd_chown_tree },
	{ "apply-manifest", cmd_apply_manifest },
	{ "relink", cmd_relink },
	{ "ls", cmd_ls },
	{ "stat", cmd_stat },
	{ "resolve", cmd_resolve },
	{ "read", cmd_read },
	{ "write", cmd_write },
	{ "mkdir", cmd_mkdir },
	{ "rename", cmd_rename },
	{ "symlink", cmd_symlink },
	{ "kill-session", cmd_kill_session },
	{ "exec-record", cmd_exec_record },
	{ "nsexec", cmd_nsexec },
	{ "utimes", cmd_utimes },
	{ "size", cmd_size },
	{ "list-sockets", cmd_list_sockets },
};

#define COMMAND_COUNT (sizeof(COMMANDS) / sizeof(COMMANDS[0]))

/*
 * Runs the `--guard DIRECTORY` pairs ztroot.h describes and removes them from argv, so a
 * subcommand never sees them. Arguments after a lone "--" belong to a program the
 * subcommand starts and are left alone.
 */
static int take_guards(const char *command, int argc, char **argv)
{
	int kept = 1;

	for (int i = 1; i < argc; i++) {
		if (strcmp(argv[i], "--") == 0) {
			while (i < argc)
				argv[kept++] = argv[i++];
			break;
		}
		if (strcmp(argv[i], "--guard") == 0) {
			if (i + 1 >= argc) {
				fprintf(stderr, "ztroot %s: --guard needs a directory\n", command);
				exit(2);
			}
			ztroot_guard(command, argv[i + 1]);
			i++;
			continue;
		}
		argv[kept++] = argv[i];
	}
	argv[kept] = NULL;
	return kept;
}

int main(int argc, char **argv)
{
	if (argc >= 2) {
		for (size_t i = 0; i < COMMAND_COUNT; i++) {
			if (strcmp(argv[1], COMMANDS[i].name) == 0) {
				int count = take_guards(COMMANDS[i].name, argc - 1, argv + 1);

				return COMMANDS[i].run(count, argv + 1);
			}
		}
	}
	fprintf(stderr, "usage: ztroot SUBCOMMAND [ARGUMENT...]\nsubcommands:");
	for (size_t i = 0; i < COMMAND_COUNT; i++)
		fprintf(stderr, " %s", COMMANDS[i].name);
	fprintf(stderr, "\n");
	return 2;
}
