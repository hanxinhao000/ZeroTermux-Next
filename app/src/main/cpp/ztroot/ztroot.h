/*
 * libztroot.so: one executable run as root through su, with a subcommand per job
 * (doc/runtime.md, "Runtime engine"):
 *
 *     libztroot.so SUBCOMMAND [ARGUMENT...]
 *
 * main.c holds the table of subcommands; each lives in its own cmd_<name>.c. A subcommand
 * gets argv as it was passed, argv[0] being its own name, returns the exit status of the
 * job, and reports a failure on standard error with ztroot_fail(), in one fixed line:
 *
 *     ztroot-error cmd=<subcommand> step=<step> errno=<NAME> subject=<subject> message=<text>
 *
 * <NAME> is the errno name (EPERM, ENOENT; E<number> for one not in the table), <step> what
 * was being done, <subject> the path or name it was done to, which runs up to " message=",
 * and <text> the system's description. The process then exits with status 1. Usage errors
 * (an unknown subcommand, too few arguments) exit with status 2 and no such line.
 */
#ifndef ZTROOT_H
#define ZTROOT_H

#include <stddef.h>

/* The errno name of [number]; "E<number>" in [buffer] when the table lacks it. */
const char *ztroot_errno_name(int number, char *buffer, size_t size);

/* Prints the failure line for the current errno and exits with status 1. */
void ztroot_fail(const char *command, const char *step, const char *subject) __attribute__((noreturn));

/* "directory/name" in newly allocated memory; fails like ztroot_fail() when out of memory. */
char *ztroot_join(const char *command, const char *directory, const char *name);

int cmd_nsexec(int argc, char **argv);

#endif
