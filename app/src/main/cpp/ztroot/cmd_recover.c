/*
 * recover DIRECTORY
 *
 * Finishes what `ruri -U` could not, as root, in the mount namespace it runs in (the
 * caller uses su --mount-master): a corrupt .rurienv stops ruri before it touches
 * anything, and ruri's own sweep only knows the canonical spelling of the directory.
 *
 *   1. kills every process whose /proc/<pid>/root is DIRECTORY (the check ruri's own
 *      fallback uses; the cgroup path needs the container id the corrupt file lacks);
 *   2. detaches every mount at or under DIRECTORY, deepest first, by the mount table's
 *      reverse order, with umount2(MNT_DETACH | MNT_FORCE) (fuse mounts: MNT_DETACH only,
 *      forcing them can hang), sweeping again until the table is clear, at most 8 times;
 *      the same alias spellings the guard knows (ztroot_mount_matches) are matched;
 *   3. clears the immutable bit of DIRECTORY/.rurienv and removes it and
 *      DIRECTORY/.ruri_umounted (already absent is fine).
 *
 * A mount that is already gone (ENOENT, EINVAL) counts as detached. If mounts remain
 * after the last sweep the job fails with step=umount and the last errno, after step 3
 * has run; the caller re-checks with the guard and judges by that, not by this status.
 *
 * Standard output: `KILLED <processes>`, `UNMOUNTED <mounts>`, `CLEARED` once each.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#ifdef __linux__
#include <sys/mount.h>
#endif
#include <sys/stat.h>
#include <unistd.h>

#include "ztroot.h"

#define MAX_SWEEPS 8

#ifdef __linux__
#ifndef MNT_DETACH
#define MNT_DETACH 2
#endif
#ifndef MNT_FORCE
#define MNT_FORCE 1
#endif
#else
/* Only the Linux build mounts anything; the host unit tests on other systems stop here. */
#define MNT_DETACH 2
#define MNT_FORCE 1
static int umount2(const char *target, int flags)
{
	(void)target;
	(void)flags;
	errno = ENOSYS;
	return -1;
}
#endif

static const char *proc_directory(void)
{
#ifdef ZTROOT_HOST_TEST
	if (getenv("ZTROOT_PROC_DIR") != NULL)
		return getenv("ZTROOT_PROC_DIR");
#endif
	return "/proc";
}

static const char *mountinfo_file(void)
{
#ifdef ZTROOT_HOST_TEST
	if (getenv("ZTROOT_MOUNTINFO_FILE") != NULL)
		return getenv("ZTROOT_MOUNTINFO_FILE");
#endif
	return "/proc/self/mountinfo";
}

static unsigned long kill_rooted(const char *root)
{
	const char *proc = proc_directory();
	DIR *dir = opendir(proc);
	struct dirent *entry;
	unsigned long killed = 0;

	if (dir == NULL)
		ztroot_fail("recover", "read-proc", proc);
	while ((entry = readdir(dir)) != NULL) {
		char link[PATH_MAX], target[PATH_MAX];
		char *end;
		long pid = strtol(entry->d_name, &end, 10);
		ssize_t size;

		if (*end != '\0' || end == entry->d_name || pid <= 0 || pid == getpid())
			continue;
		snprintf(link, sizeof(link), "%s/%s/root", proc, entry->d_name);
		size = readlink(link, target, sizeof(target) - 1);
		if (size < 0)
			continue;
		target[size] = '\0';
		if (strcmp(target, root) != 0)
			continue;
		if (kill((pid_t)pid, SIGKILL) != 0 && errno != ESRCH)
			ztroot_fail("recover", "kill", link);
		killed++;
	}
	closedir(dir);
	return killed;
}

/* Decodes the \NNN octal escapes the kernel writes for space, tab, newline and backslash. */
static void unescape(char *field)
{
	char *out = field;

	for (char *in = field; *in != '\0'; ) {
		if (in[0] == '\\' && in[1] >= '0' && in[1] <= '7' && in[2] >= '0' && in[2] <= '7' &&
		    in[3] >= '0' && in[3] <= '7') {
			*out++ = (char)(((in[1] - '0') << 6) | ((in[2] - '0') << 3) | (in[3] - '0'));
			in += 4;
		} else {
			*out++ = *in++;
		}
	}
	*out = '\0';
}

struct mount {
	char *point;
	int fuse;
};

/* The mounts at or under [root], in table order. */
static size_t read_mounts(const char *root, struct mount **found)
{
	const char *table = mountinfo_file();
	FILE *file = fopen(table, "r");
	char *line = NULL;
	size_t capacity = 0, count = 0, room = 0;

	*found = NULL;
	if (file == NULL)
		ztroot_fail("recover", "read-mounts", table);
	while (getline(&line, &capacity, file) > 0) {
		char *save = NULL, *token;
		int index = 0, fuse = 0, seen_dash = 0;
		char *point = NULL;

		for (token = strtok_r(line, " \n", &save); token != NULL; token = strtok_r(NULL, " \n", &save)) {
			if (index == 4)
				point = token;
			if (seen_dash) {
				fuse = strncmp(token, "fuse", 4) == 0;
				break;
			}
			if (strcmp(token, "-") == 0 && index >= 6)
				seen_dash = 1;
			index++;
		}
		if (point == NULL)
			continue;
		unescape(point);
		if (!ztroot_mount_matches(root, point))
			continue;
		if (count == room) {
			room = room == 0 ? 32 : room * 2;
			*found = realloc(*found, room * sizeof(**found));
			if (*found == NULL)
				ztroot_fail("recover", "allocate", table);
		}
		(*found)[count].point = strdup(point);
		(*found)[count].fuse = fuse;
		if ((*found)[count].point == NULL)
			ztroot_fail("recover", "allocate", table);
		count++;
	}
	if (ferror(file))
		ztroot_fail("recover", "read-mounts", table);
	fclose(file);
	free(line);
	return count;
}

static void free_mounts(struct mount *mounts, size_t count)
{
	for (size_t i = 0; i < count; i++)
		free(mounts[i].point);
	free(mounts);
}

static void remove_marker(const char *root, const char *name, int clear)
{
	char path[PATH_MAX];

	if (strlen(root) + strlen(name) + 2 > sizeof(path))
		ztroot_fail_errno("recover", "build-path", root, ENAMETOOLONG);
	snprintf(path, sizeof(path), "%s/%s", root, name);
	if (clear && ztroot_clear_immutable(AT_FDCWD, path) != 0 && errno != ENOENT)
		ztroot_fail("recover", "clear-immutable", path);
	if (unlink(path) != 0 && errno != ENOENT)
		ztroot_fail("recover", "unlink", path);
}

int cmd_recover(int argc, char **argv)
{
	char *root;
	unsigned long killed, unmounted = 0;
	int last_errno = 0;
	struct mount *mounts = NULL;
	size_t count = 0;
	char subject[PATH_MAX];

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot recover DIRECTORY\n");
		return 2;
	}
	root = ztroot_mount_root("recover", argv[1]);
	killed = kill_rooted(root);
	subject[0] = '\0';
	for (int sweep = 0; sweep < MAX_SWEEPS; sweep++) {
		count = read_mounts(root, &mounts);
		if (count == 0)
			break;
		last_errno = 0;
		/* The table lists a parent before what is mounted on it, so detach from the end. */
		for (size_t i = count; i > 0; i--) {
			struct mount *mount = &mounts[i - 1];
			int status = umount2(mount->point, mount->fuse ? MNT_DETACH : (MNT_DETACH | MNT_FORCE));

			if (status != 0 && !mount->fuse)
				status = umount2(mount->point, MNT_DETACH);
			if (status == 0) {
				unmounted++;
			} else if (errno != ENOENT && errno != EINVAL) {
				last_errno = errno;
				snprintf(subject, sizeof(subject), "%s", mount->point);
			}
		}
		free_mounts(mounts, count);
		mounts = NULL;
		count = 0;
	}
	/* One more read after the last sweep decides whether anything is left. */
	count = read_mounts(root, &mounts);
	if (count > 0 && subject[0] == '\0')
		snprintf(subject, sizeof(subject), "%s", mounts[0].point);
	free_mounts(mounts, count);
	remove_marker(root, ".rurienv", 1);
	remove_marker(root, ".ruri_umounted", 0);
	printf("KILLED %lu\nUNMOUNTED %lu\nCLEARED\n", killed, unmounted);
	fflush(stdout);
	if (count > 0)
		ztroot_fail_errno("recover", "umount", subject, last_errno != 0 ? last_errno : EBUSY);
	return 0;
}
