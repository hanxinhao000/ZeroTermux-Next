#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "fsutil.h"
#include "ztroot.h"

#define ZT_MAX_DEPTH 512

int zt_root_open(const char *root)
{
	return open(root, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
}

static void close_to(int *fds, char **names, int *depth, int target)
{
	while (*depth > target) {
		close(fds[*depth]);
		free(names[*depth]);
		(*depth)--;
	}
}

int zt_walk(int rootfd, const char *path, int follow_last, struct zt_path *out)
{
	int fds[ZT_MAX_DEPTH + 1];
	char *names[ZT_MAX_DEPTH + 1];
	int depth = 0, links = 0, failed = 0;
	char *buffer = strdup(path);
	char *cursor = buffer;
	char final_name[NAME_MAX + 1];
	int have_final = 0;

	if (buffer == NULL)
		return -1;
	fds[0] = dup(rootfd);
	if (fds[0] < 0) {
		free(buffer);
		return -1;
	}
	names[0] = NULL;

	for (;;) {
		char name[NAME_MAX + 1];
		size_t length;
		int last;
		struct stat st;

		while (*cursor == '/')
			cursor++;
		if (*cursor == '\0')
			break;
		length = strcspn(cursor, "/");
		if (length > NAME_MAX) {
			errno = ENAMETOOLONG;
			failed = 1;
			break;
		}
		memcpy(name, cursor, length);
		name[length] = '\0';
		cursor += length;
		while (*cursor == '/')
			cursor++;
		last = *cursor == '\0';

		if (strcmp(name, ".") == 0)
			continue;
		if (strcmp(name, "..") == 0) {
			if (depth > 0)
				close_to(fds, names, &depth, depth - 1);
			continue;
		}
		if (last && !follow_last) {
			memcpy(final_name, name, length + 1);
			have_final = 1;
			break;
		}
		if (fstatat(fds[depth], name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
			if (errno == ENOENT && last) {
				memcpy(final_name, name, length + 1);
				have_final = 1;
				break;
			}
			failed = 1;
			break;
		}
		if (S_ISLNK(st.st_mode)) {
			char target[PATH_MAX + 1];
			ssize_t size;
			char *expanded;

			if (++links > ZT_MAX_LINKS) {
				errno = ELOOP;
				failed = 1;
				break;
			}
			size = readlinkat(fds[depth], name, target, PATH_MAX);
			if (size < 0) {
				failed = 1;
				break;
			}
			if (size == 0) {
				errno = ENOENT;
				failed = 1;
				break;
			}
			target[size] = '\0';
			if (target[0] == '/')
				close_to(fds, names, &depth, 0);
			expanded = malloc((size_t)size + 1 + strlen(cursor) + 1);
			if (expanded == NULL) {
				failed = 1;
				break;
			}
			sprintf(expanded, "%s/%s", target, cursor);
			free(buffer);
			buffer = expanded;
			cursor = buffer;
			continue;
		}
		if (S_ISDIR(st.st_mode) && !last) {
			int next;

			if (depth >= ZT_MAX_DEPTH) {
				errno = ENAMETOOLONG;
				failed = 1;
				break;
			}
			next = openat(fds[depth], name, O_RDONLY | O_DIRECTORY | O_NOFOLLOW | O_CLOEXEC);
			if (next < 0) {
				failed = 1;
				break;
			}
			depth++;
			fds[depth] = next;
			names[depth] = strdup(name);
			if (names[depth] == NULL) {
				failed = 1;
				break;
			}
			continue;
		}
		if (!last) {
			errno = ENOTDIR;
			failed = 1;
			break;
		}
		memcpy(final_name, name, length + 1);
		have_final = 1;
		break;
	}

	if (!failed) {
		size_t used = 0;

		out->guest[0] = '\0';
		for (int i = 1; i <= depth; i++) {
			size_t part = strlen(names[i]);

			if (used + part + 2 > sizeof(out->guest)) {
				errno = ENAMETOOLONG;
				failed = 1;
				break;
			}
			out->guest[used++] = '/';
			memcpy(out->guest + used, names[i], part);
			used += part;
			out->guest[used] = '\0';
		}
		if (!failed && used == 0)
			strcpy(out->guest, "/");
	}
	if (failed) {
		int saved = errno;

		close_to(fds, names, &depth, 0);
		close(fds[0]);
		free(buffer);
		errno = saved;
		return -1;
	}
	out->dirfd = fds[depth];
	strcpy(out->name, have_final ? final_name : ".");
	/* The directory the caller keeps stays open; everything above it is closed. */
	for (int i = 0; i < depth; i++)
		close(fds[i]);
	for (int i = 1; i <= depth; i++)
		free(names[i]);
	free(buffer);
	return 0;
}

void zt_path_close(struct zt_path *path)
{
	if (path->dirfd >= 0)
		close(path->dirfd);
	path->dirfd = -1;
}

int zt_path_guest(const struct zt_path *path, char *buffer, size_t size)
{
	int written;

	if (strcmp(path->name, ".") == 0)
		written = snprintf(buffer, size, "%s", path->guest);
	else if (strcmp(path->guest, "/") == 0)
		written = snprintf(buffer, size, "/%s", path->name);
	else
		written = snprintf(buffer, size, "%s/%s", path->guest, path->name);
	if (written < 0 || (size_t)written >= size) {
		errno = ENAMETOOLONG;
		return -1;
	}
	return 0;
}

const char *zt_take_option(int *argc, char **argv, const char *name)
{
	for (int i = 1; i < *argc; i++) {
		if (strcmp(argv[i], "--") == 0)
			return NULL;
		if (strcmp(argv[i], name) == 0) {
			const char *value;

			if (i + 1 >= *argc) {
				fprintf(stderr, "ztroot %s: %s needs a value\n", argv[0], name);
				exit(2);
			}
			value = argv[i + 1];
			for (int j = i + 2; j < *argc; j++)
				argv[j - 2] = argv[j];
			*argc -= 2;
			argv[*argc] = NULL;
			return value;
		}
	}
	return NULL;
}

int zt_take_flag(int *argc, char **argv, const char *name)
{
	for (int i = 1; i < *argc; i++) {
		if (strcmp(argv[i], "--") == 0)
			return 0;
		if (strcmp(argv[i], name) == 0) {
			for (int j = i + 1; j < *argc; j++)
				argv[j - 1] = argv[j];
			(*argc)--;
			argv[*argc] = NULL;
			return 1;
		}
	}
	return 0;
}

void zt_print_mounts(const char *command)
{
	FILE *file = fopen("/proc/self/mounts", "r");
	char chunk[4096];
	size_t count;

#ifdef ZTROOT_HOST_TEST
	if (getenv("ZTROOT_MOUNTS_FILE") != NULL) {
		if (file != NULL)
			fclose(file);
		file = fopen(getenv("ZTROOT_MOUNTS_FILE"), "r");
	}
#endif
	if (file == NULL)
		ztroot_fail(command, "read-mounts", "/proc/self/mounts");
	while ((count = fread(chunk, 1, sizeof(chunk), file)) > 0)
		fwrite(chunk, 1, count, stdout);
	if (ferror(file))
		ztroot_fail(command, "read-mounts", "/proc/self/mounts");
	fclose(file);
	fputc('\0', stdout);
}

void zt_print_meta(const struct stat *st)
{
	printf("%x|%lld|%lld", (unsigned)st->st_mode, (long long)st->st_size, (long long)st->st_mtime);
	fputc('\0', stdout);
}

void zt_print_link(const char *command, int rootfd, int dirfd, const char *name, const char *guest_path)
{
	char target[PATH_MAX + 1];
	ssize_t size = readlinkat(dirfd, name, target, PATH_MAX);
	struct zt_path resolved;
	struct stat st;
	int is_dir = 0;

	if (size < 0)
		ztroot_fail(command, "readlink", name);
	fwrite(target, 1, (size_t)size, stdout);
	fputc('\0', stdout);
	if (zt_walk(rootfd, guest_path, 1, &resolved) == 0) {
		is_dir = fstatat(resolved.dirfd, resolved.name, &st, AT_SYMLINK_NOFOLLOW) == 0 && S_ISDIR(st.st_mode);
		zt_path_close(&resolved);
	}
	fputs(is_dir ? "1" : "0", stdout);
	fputc('\0', stdout);
}
