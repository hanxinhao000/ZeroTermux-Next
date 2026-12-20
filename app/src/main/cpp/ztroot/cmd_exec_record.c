/*
 * exec-record RECORD [--ready READY] -- COMMAND [ARGUMENT...]
 *
 * Writes "<pid> <start time>\n" to RECORD and then replaces itself with COMMAND (searched on
 * PATH like a shell's exec), so the pid recorded is the pid COMMAND keeps. <start time> is
 * field 22 of /proc/<pid>/stat, which pins the pid against reuse: kill-session refuses a
 * process whose start time differs. The plugin runner uses it for engines it starts through
 * su, whose /proc entries the app cannot read.
 *
 * With --ready, READY is created (empty) right before the exec. The su shell has read its
 * whole script by then and is gone, so whatever the caller writes to standard input from the
 * moment READY exists reaches COMMAND and not a shell that would drop it.
 *
 * RECORD and READY are opened for writing and not followed when they are symlinks; RECORD is
 * truncated, both are created with mode 0600 when missing. Nothing is printed on success.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "ztroot.h"

#define COMMAND "exec-record"

static void write_all(int fd, const char *path, const char *text)
{
	size_t length = strlen(text);

	while (length > 0) {
		ssize_t written = write(fd, text, length);

		if (written < 0) {
			if (errno == EINTR)
				continue;
			ztroot_fail(COMMAND, "write", path);
		}
		text += written;
		length -= (size_t)written;
	}
}

int cmd_exec_record(int argc, char **argv)
{
	const char *record, *ready = NULL;
	char start[32], line[96];
	int index = 2, fd;

	if (argc < 4) {
		fprintf(stderr, "usage: ztroot exec-record RECORD [--ready READY] -- COMMAND [ARGUMENT...]\n");
		return 2;
	}
	record = argv[1];
	if (strcmp(argv[index], "--ready") == 0) {
		if (argc < index + 4) {
			fprintf(stderr, "usage: ztroot exec-record RECORD [--ready READY] -- COMMAND [ARGUMENT...]\n");
			return 2;
		}
		ready = argv[index + 1];
		index += 2;
	}
	if (strcmp(argv[index], "--") != 0 || index + 1 >= argc) {
		fprintf(stderr, "usage: ztroot exec-record RECORD [--ready READY] -- COMMAND [ARGUMENT...]\n");
		return 2;
	}
	if (ztroot_process_start_time(getpid(), start, sizeof(start)) != 0)
		ztroot_fail(COMMAND, "read-start-time", "/proc/self/stat");
	snprintf(line, sizeof(line), "%ld %s\n", (long)getpid(), start);
	fd = open(record, O_WRONLY | O_CREAT | O_TRUNC | O_NOFOLLOW | O_CLOEXEC, 0600);
	if (fd < 0)
		ztroot_fail(COMMAND, "open-record", record);
	write_all(fd, record, line);
	if (close(fd) != 0)
		ztroot_fail(COMMAND, "write", record);
	if (ready != NULL) {
		fd = open(ready, O_WRONLY | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
		if (fd < 0)
			ztroot_fail(COMMAND, "open-ready", ready);
		close(fd);
	}
	execvp(argv[index + 1], argv + index + 1);
	ztroot_fail(COMMAND, "exec", argv[index + 1]);
}
