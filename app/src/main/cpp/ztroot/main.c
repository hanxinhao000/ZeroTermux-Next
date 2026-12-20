#include <stdio.h>
#include <string.h>

#include "ztroot.h"

/* The subcommands: add a row here and a cmd_<name>.c for a new job. */
static const struct {
	const char *name;
	int (*run)(int argc, char **argv);
} COMMANDS[] = {
	{ "nsexec", cmd_nsexec },
};

int main(int argc, char **argv)
{
	if (argc >= 2) {
		for (size_t i = 0; i < sizeof(COMMANDS) / sizeof(COMMANDS[0]); i++) {
			if (strcmp(argv[1], COMMANDS[i].name) == 0)
				return COMMANDS[i].run(argc - 1, argv + 1);
		}
	}
	fprintf(stderr, "usage: ztroot SUBCOMMAND [ARGUMENT...]\nsubcommands:");
	for (size_t i = 0; i < sizeof(COMMANDS) / sizeof(COMMANDS[0]); i++)
		fprintf(stderr, " %s", COMMANDS[i].name);
	fprintf(stderr, "\n");
	return 2;
}
