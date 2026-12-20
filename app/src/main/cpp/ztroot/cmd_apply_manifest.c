/*
 * apply-manifest ROOT LIST
 *
 * Gives the entries of a rootfs the owners and special mode bits its archive recorded
 * (rootfs.owners.json, simplified by the app into LIST), as root, after chown-tree has made
 * everything root:root. LIST is a sequence of NUL-terminated fields, four per entry:
 *
 *     UID \0 GID \0 MODE \0 PATH \0
 *
 * UID, GID and MODE are decimal; MODE is the full mode (07777 bits). PATH is relative to
 * ROOT. Every entry is walked from ROOT one component at a time with openat(O_NOFOLLOW),
 * so a guest's symlink can never turn a guest path into a host path; an entry is skipped,
 * and named on standard output, when its path is empty, absolute or has an empty, "." or
 * ".." component (`SKIP bad-path`), when an ancestor is a symlink or not a directory
 * (`SKIP ancestor`), or when it no longer exists (`SKIP missing`). A skip is a
 * non-error: the archive can name what a session has since replaced.
 *
 * Pass one lchowns every entry whose owner is not root:root; pass two chmods the entries
 * with special bits (setuid, setgid, sticky) that are regular files or directories, after
 * every chown, which would clear them. Links keep their owner only.
 *
 * Standard output: `SKIP <reason> <path>` lines, then `APPLIED <chowned> <chmodded> <skipped>`.
 * Standard error: PROGRESS <entries done> <entries in both passes>.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ztroot.h"

struct entry {
	unsigned long uid;
	unsigned long gid;
	unsigned long mode;
	const char *path;
};

enum resolve_result { RESOLVED, BAD_PATH, ANCESTOR, MISSING };

static const char *const REASONS[] = { "", "bad-path", "ancestor", "missing" };

/*
 * Opens the directory holding [path] below [root_fd]; on success [*name] is the last
 * component inside it. The caller closes the returned descriptor.
 */
static enum resolve_result resolve(int root_fd, const char *path, int *parent, const char **name)
{
	char copy[PATH_MAX];
	char *component, *next;
	int fd;

	if (path[0] == '\0' || path[0] == '/' || strlen(path) >= PATH_MAX)
		return BAD_PATH;
	strcpy(copy, path);
	for (component = copy; ; component = next + 1) {
		next = strchr(component, '/');
		if (next != NULL)
			*next = '\0';
		if (component[0] == '\0' || strcmp(component, ".") == 0 || strcmp(component, "..") == 0)
			return BAD_PATH;
		if (next == NULL)
			break;
	}
	fd = dup(root_fd);
	if (fd < 0)
		ztroot_fail("apply-manifest", "dup", path);
	strcpy(copy, path);
	for (component = copy; ; component = next + 1) {
		next = strchr(component, '/');
		if (next == NULL) {
			/* The final name stays in [path]'s own storage so the caller can use it. */
			*name = path + (component - copy);
			*parent = fd;
			return RESOLVED;
		}
		*next = '\0';
		{
			int child = openat(fd, component, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
			int saved = errno;

			close(fd);
			if (child < 0) {
				if (saved == ENOENT)
					return MISSING;
				if (saved == ELOOP || saved == ENOTDIR)
					return ANCESTOR;
				errno = saved;
				ztroot_fail("apply-manifest", "open", path);
			}
			fd = child;
		}
	}
}

static unsigned long parse_number(const char *text, const char *what)
{
	char *end;
	unsigned long value;

	errno = 0;
	value = strtoul(text, &end, 10);
	if (*text == '\0' || *end != '\0' || errno != 0)
		ztroot_fail_errno("apply-manifest", what, text, EINVAL);
	return value;
}

int cmd_apply_manifest(int argc, char **argv)
{
	size_t length, count = 0, capacity = 0;
	char *data, *cursor, *end;
	struct entry *entries = NULL;
	unsigned long long done = 0, chowned = 0, chmodded = 0, skipped = 0, total;
	int root_fd;

	if (argc != 3 || argv[1][0] != '/') {
		fprintf(stderr, "usage: ztroot apply-manifest ROOT LIST\n");
		return 2;
	}
	data = ztroot_read_file("apply-manifest", argv[2], &length);
	cursor = data;
	end = data + length;
	while (cursor < end) {
		char *fields[4];

		for (int i = 0; i < 4; i++) {
			char *stop = memchr(cursor, '\0', (size_t)(end - cursor));

			if (stop == NULL)
				ztroot_fail_errno("apply-manifest", "parse-list", argv[2], EINVAL);
			fields[i] = cursor;
			cursor = stop + 1;
		}
		if (count == capacity) {
			capacity = capacity == 0 ? 256 : capacity * 2;
			entries = realloc(entries, capacity * sizeof(*entries));
			if (entries == NULL)
				ztroot_fail("apply-manifest", "allocate", argv[2]);
		}
		entries[count].uid = parse_number(fields[0], "uid");
		entries[count].gid = parse_number(fields[1], "gid");
		entries[count].mode = parse_number(fields[2], "mode");
		entries[count].path = fields[3];
		if (entries[count].uid > 0xfffffffeUL || entries[count].gid > 0xfffffffeUL ||
		    entries[count].mode > 07777)
			ztroot_fail_errno("apply-manifest", "parse-list", fields[3], EINVAL);
		count++;
	}
	total = 2 * (unsigned long long)count;
	root_fd = open(argv[1], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
	if (root_fd < 0)
		ztroot_fail("apply-manifest", "open-root", argv[1]);

	for (size_t i = 0; i < count; i++) {
		struct entry *entry = &entries[i];
		int parent;
		const char *name;
		enum resolve_result result;

		done++;
		ztroot_progress(done, total, 0);
		if (entry->uid == 0 && entry->gid == 0)
			continue;
		result = resolve(root_fd, entry->path, &parent, &name);
		if (result == RESOLVED) {
			if (fchownat(parent, name, (uid_t)entry->uid, (gid_t)entry->gid, AT_SYMLINK_NOFOLLOW) == 0) {
				chowned++;
			} else if (errno == ENOENT) {
				result = MISSING;
			} else {
				ztroot_fail("apply-manifest", "chown", entry->path);
			}
			close(parent);
		}
		if (result != RESOLVED) {
			printf("SKIP %s %s\n", REASONS[result], entry->path);
			skipped++;
		}
	}
	for (size_t i = 0; i < count; i++) {
		struct entry *entry = &entries[i];
		int parent, fd;
		const char *name;
		struct stat st;
		enum resolve_result result;

		done++;
		ztroot_progress(done, total, 0);
		if ((entry->mode & 07000) == 0)
			continue;
		result = resolve(root_fd, entry->path, &parent, &name);
		if (result != RESOLVED) {
			if (entry->uid == 0 && entry->gid == 0) {
				printf("SKIP %s %s\n", REASONS[result], entry->path);
				skipped++;
			}
			continue;
		}
		if (fstatat(parent, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
			int saved = errno;

			close(parent);
			if (saved == ENOENT) {
				if (entry->uid == 0 && entry->gid == 0) {
					printf("SKIP missing %s\n", entry->path);
					skipped++;
				}
				continue;
			}
			errno = saved;
			ztroot_fail("apply-manifest", "stat", entry->path);
		}
		if (S_ISREG(st.st_mode) || S_ISDIR(st.st_mode)) {
			struct stat opened;

			fd = openat(parent, name, (S_ISDIR(st.st_mode) ? O_RDONLY | O_DIRECTORY : O_RDONLY | O_NONBLOCK | O_NOCTTY)
				    | O_NOFOLLOW | O_CLOEXEC);
			if (fd < 0)
				ztroot_fail("apply-manifest", "open", entry->path);
			if (fstat(fd, &opened) != 0 || opened.st_dev != st.st_dev || opened.st_ino != st.st_ino)
				ztroot_fail_errno("apply-manifest", "open", entry->path, ESTALE);
			if (fchmod(fd, (mode_t)entry->mode) != 0)
				ztroot_fail("apply-manifest", "chmod", entry->path);
			close(fd);
			chmodded++;
		}
		close(parent);
	}
	ztroot_progress(done, total, 1);
	printf("APPLIED %llu %llu %llu\n", chowned, chmodded, skipped);
	free(entries);
	free(data);
	close(root_fd);
	return 0;
}
