/*
 * kill-session [--signal NUMBER] [--verify] [--pid PID --start-time TIME] [PID...]
 *
 * Signals (default 9) every PID given, then the engine process of a plugin run: the process
 * --pid whose /proc start time is still TIME (a reused pid is left alone, a zombie counts as
 * gone). An engine that leads its own process group and session (ruri setsids) takes the
 * whole group with it, orphans a reparented child included; otherwise the one process
 * is signalled. A process that is already gone is not an error.
 *
 * With --verify, the command then waits up to two seconds for the group members and the
 * engine to disappear and fails with step=verify errno=EBUSY and the message "processes
 * survived the root kill" when any is left. This is the one liveness check that can see
 * processes of the root domain, which the app's own /proc cannot.
 *
 * Nothing is printed on success.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#include "ztroot.h"

#define COMMAND "kill-session"
#define VERIFY_MS 2000
#define POLL_MS 50

struct stat_row {
	char state;
	long pgrp;
	long session;
	char start[32];
};

/* Parses one /proc/<pid>/stat; the comm field may hold spaces and parentheses, so go from the last ')'. */
static int read_row(long pid, struct stat_row *row)
{
	char path[64], text[1024];
	FILE *file;
	size_t size;
	char *close, *cursor;
	long ppid;

	snprintf(path, sizeof(path), "/proc/%ld/stat", pid);
	file = fopen(path, "r");
	if (file == NULL)
		return -1;
	size = fread(text, 1, sizeof(text) - 1, file);
	fclose(file);
	text[size] = '\0';
	close = strrchr(text, ')');
	if (close == NULL)
		return -1;
	cursor = close + 1;
	if (sscanf(cursor, " %c %ld %ld %ld", &row->state, &ppid, &row->pgrp, &row->session) != 4)
		return -1;
	return ztroot_process_start_time(pid, row->start, sizeof(row->start));
}

static int alive(const struct stat_row *row)
{
	return row->state != 'Z' && row->state != 'X';
}

static long parse_number(const char *text, const char *what)
{
	char *end;
	long value;

	errno = 0;
	value = strtol(text, &end, 10);
	if (errno != 0 || *end != '\0' || end == text || value <= 0) {
		fprintf(stderr, "ztroot kill-session: %s must be a positive number: %s\n", what, text);
		exit(2);
	}
	return value;
}

static void send_signal(long pid, int signal_number)
{
	char subject[32];

	if (kill((pid_t)pid, signal_number) != 0 && errno != ESRCH) {
		snprintf(subject, sizeof(subject), "%ld", pid);
		ztroot_fail(COMMAND, "kill", subject);
	}
}

/* Whether a live process of group [group] exists, or the engine itself is still the recorded one. */
static int survivors(long engine, const char *start)
{
	DIR *proc = opendir("/proc");
	struct dirent *entry;
	struct stat_row row;
	int found = 0;

	if (proc == NULL)
		ztroot_fail(COMMAND, "open-proc", "/proc");
	while (!found && (entry = readdir(proc)) != NULL) {
		char *end;
		long pid = strtol(entry->d_name, &end, 10);

		if (*end != '\0' || pid <= 0)
			continue;
		if (read_row(pid, &row) != 0)
			continue;
		if (row.pgrp == engine && alive(&row))
			found = 1;
		else if (pid == engine && strcmp(row.start, start) == 0 && alive(&row))
			found = 1;
	}
	closedir(proc);
	return found;
}

static void sleep_ms(long ms)
{
	struct timespec pause = { ms / 1000, (ms % 1000) * 1000000L };

	nanosleep(&pause, NULL);
}

int cmd_kill_session(int argc, char **argv)
{
	int signal_number = SIGKILL, verify = 0;
	long engine = 0;
	const char *start = NULL;
	long *pids = calloc((size_t)argc, sizeof(long));
	int count = 0;

	if (pids == NULL)
		ztroot_fail(COMMAND, "allocate", "arguments");
	for (int i = 1; i < argc; i++) {
		if (strcmp(argv[i], "--signal") == 0 && i + 1 < argc) {
			signal_number = (int)parse_number(argv[++i], "signal");
		} else if (strcmp(argv[i], "--verify") == 0) {
			verify = 1;
		} else if (strcmp(argv[i], "--pid") == 0 && i + 1 < argc) {
			engine = parse_number(argv[++i], "pid");
		} else if (strcmp(argv[i], "--start-time") == 0 && i + 1 < argc) {
			start = argv[++i];
			parse_number(start, "start time");
		} else if (argv[i][0] == '-') {
			fprintf(stderr, "usage: ztroot kill-session [--signal NUMBER] [--verify] [--pid PID --start-time TIME] [PID...]\n");
			return 2;
		} else {
			pids[count++] = parse_number(argv[i], "pid");
		}
	}
	if ((engine != 0) != (start != NULL)) {
		fprintf(stderr, "ztroot kill-session: --pid and --start-time go together\n");
		return 2;
	}
	for (int i = 0; i < count; i++)
		send_signal(pids[i], signal_number);
	free(pids);
	if (engine == 0)
		return 0;
	{
		struct stat_row row;

		if (read_row(engine, &row) == 0 && strcmp(row.start, start) == 0 && alive(&row)) {
			if (row.pgrp == engine && row.session == engine)
				send_signal(-engine, signal_number);
			else
				send_signal(engine, signal_number);
		}
	}
	if (verify) {
		for (long waited = 0; survivors(engine, start); waited += POLL_MS) {
			if (waited >= VERIFY_MS) {
				char subject[32];

				snprintf(subject, sizeof(subject), "%ld", engine);
				ztroot_fail_name(COMMAND, "verify", "EBUSY", subject, "processes survived the root kill");
			}
			sleep_ms(POLL_MS);
		}
	}
	return 0;
}
