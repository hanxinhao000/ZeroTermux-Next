#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>

#ifdef __linux__
#include <linux/fs.h>
#endif

#include "ztroot.h"

void ztroot_fail_errno(const char *command, const char *step, const char *subject, int number)
{
	char name[16];

	fprintf(stderr, "ztroot-error cmd=%s step=%s errno=%s subject=%s message=%s\n",
		command, step, ztroot_errno_name(number, name, sizeof(name)), subject, strerror(number));
	exit(1);
}

void ztroot_fail_name(const char *command, const char *step, const char *name, const char *subject,
		      const char *message)
{
	fprintf(stderr, "ztroot-error cmd=%s step=%s errno=%s subject=%s message=%s\n",
		command, step, name, subject, message);
	exit(1);
}

void ztroot_progress(unsigned long long done, unsigned long long total, int force)
{
	static struct timespec last;
	struct timespec now;

	clock_gettime(CLOCK_MONOTONIC, &now);
	if (!force && (now.tv_sec - last.tv_sec) * 1000 + (now.tv_nsec - last.tv_nsec) / 1000000 < 200)
		return;
	last = now;
	fprintf(stderr, "PROGRESS %llu %llu\n", done, total);
	fflush(stderr);
}

int ztroot_clear_immutable(int dirfd, const char *name)
{
#ifdef __linux__
	struct stat st;
	int fd, flags, saved;

	if (fstatat(dirfd, name, &st, AT_SYMLINK_NOFOLLOW) != 0)
		return -1;
	if (!S_ISREG(st.st_mode) && !S_ISDIR(st.st_mode))
		return 0;
	fd = openat(dirfd, name, O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_NOCTTY | O_CLOEXEC);
	if (fd < 0)
		return -1;
	if (ioctl(fd, FS_IOC_GETFLAGS, &flags) != 0) {
		/* Filesystems without chattr flags (fuse, vfat, tmpfs) have nothing to clear. */
		saved = errno;
		close(fd);
		errno = saved;
		return (saved == ENOTTY || saved == EOPNOTSUPP || saved == EINVAL || saved == ENOSYS) ? 0 : -1;
	}
	if ((flags & (FS_IMMUTABLE_FL | FS_APPEND_FL)) != 0) {
		flags &= ~(FS_IMMUTABLE_FL | FS_APPEND_FL);
		if (ioctl(fd, FS_IOC_SETFLAGS, &flags) != 0) {
			saved = errno;
			close(fd);
			errno = saved;
			return -1;
		}
	}
	close(fd);
#else
	(void)dirfd;
	(void)name;
#endif
	return 0;
}

char *ztroot_mount_root(const char *command, const char *directory)
{
	char *resolved;
	size_t length;

	if (directory[0] != '/')
		ztroot_fail_errno(command, "check-path", directory, EINVAL);
	resolved = realpath(directory, NULL);
	if (resolved == NULL) {
		resolved = strdup(directory);
		if (resolved == NULL)
			ztroot_fail(command, "allocate", directory);
		length = strlen(resolved);
		while (length > 1 && resolved[length - 1] == '/')
			resolved[--length] = '\0';
	}
	if (strcmp(resolved, "/") == 0)
		ztroot_fail_errno(command, "check-path", directory, EINVAL);
	return resolved;
}

/* The start of the last four path components of [root], or NULL when there are fewer than two. */
static const char *mount_anchor(const char *root)
{
	size_t length = strlen(root);
	size_t components = 0;
	const char *tail = NULL;

	for (size_t i = 0; i < length; i++) {
		if (root[i] == '/' && i + 1 < length && root[i + 1] != '/')
			components++;
	}
	if (components < 2)
		return NULL;
	{
		size_t skip = components > 4 ? components - 4 : 0;

		for (size_t i = 0; i < length; i++) {
			if (root[i] == '/' && i + 1 < length && root[i + 1] != '/') {
				if (skip == 0) {
					tail = root + i + 1;
					break;
				}
				skip--;
			}
		}
	}
	return tail;
}

int ztroot_mount_matches(const char *root, const char *mount_point)
{
	size_t root_length = strlen(root);
	const char *anchor;
	size_t anchor_length, point_length;

	if (strncmp(mount_point, root, root_length) == 0 &&
	    (mount_point[root_length] == '\0' || mount_point[root_length] == '/'))
		return 1;
	anchor = mount_anchor(root);
	if (anchor == NULL)
		return 0;
	anchor_length = strlen(anchor);
	point_length = strlen(mount_point);
	if (point_length > anchor_length && strcmp(mount_point + point_length - anchor_length, anchor) == 0 &&
	    mount_point[point_length - anchor_length - 1] == '/')
		return 1;
	for (const char *at = mount_point; (at = strstr(at, anchor)) != NULL; at++) {
		if (at > mount_point && at[-1] == '/' && at[anchor_length] == '/')
			return 1;
	}
	return 0;
}

/* Resolves the \NNN octal escapes the kernel writes for space, tab, newline and backslash. */
static void unescape_mount_point(char *field)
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

void ztroot_guard(const char *command, const char *directory)
{
	char *root = ztroot_mount_root(command, directory);
	const char *table = "/proc/self/mounts";
	char *line = NULL;
	size_t capacity = 0;
	FILE *file;

#ifdef ZTROOT_HOST_TEST
	if (getenv("ZTROOT_MOUNTS_FILE") != NULL)
		table = getenv("ZTROOT_MOUNTS_FILE");
#endif
	file = fopen(table, "r");
	if (file == NULL)
		ztroot_fail(command, "read-mounts", table);
	while (getline(&line, &capacity, file) > 0) {
		char *device = strtok(line, " ");
		char *mount_point = device != NULL ? strtok(NULL, " ") : NULL;

		if (mount_point == NULL)
			continue;
		unescape_mount_point(mount_point);
		if (ztroot_mount_matches(root, mount_point)) {
			char message[PATH_MAX + 32];

			snprintf(message, sizeof(message), "Mounts remain under %s (at %s)", root, mount_point);
			ztroot_fail_name(command, "mounts", "EBUSY", root, message);
		}
	}
	if (ferror(file))
		ztroot_fail(command, "read-mounts", table);
	fclose(file);
	free(line);
	free(root);
}

int ztroot_process_start_time(long pid, char *buffer, size_t size)
{
	char path[64], text[1024];
	FILE *file;
	size_t length;
	char *cursor;
	int field = 0;

	snprintf(path, sizeof(path), "/proc/%ld/stat", pid);
	file = fopen(path, "r");
	if (file == NULL)
		return -1;
	length = fread(text, 1, sizeof(text) - 1, file);
	fclose(file);
	text[length] = '\0';
	/* The comm field may hold spaces and parentheses, so count from the last ')'. */
	cursor = strrchr(text, ')');
	if (cursor == NULL)
		return -1;
	/* After it: state is field 3, so the start time (field 22) is the 20th word. */
	for (cursor++; *cursor != '\0'; ) {
		char *word;
		size_t word_length;

		while (*cursor == ' ')
			cursor++;
		word = cursor;
		while (*cursor != ' ' && *cursor != '\0' && *cursor != '\n')
			cursor++;
		word_length = (size_t)(cursor - word);
		if (word_length == 0)
			return -1;
		if (++field == 20) {
			if (word_length >= size)
				return -1;
			memcpy(buffer, word, word_length);
			buffer[word_length] = '\0';
			return 0;
		}
		if (*cursor == '\n')
			break;
	}
	return -1;
}

#ifdef __linux__
static char **mount_points;
static size_t mount_count;

static const char *mount_table_path(void)
{
#ifdef ZTROOT_HOST_TEST
	if (getenv("ZTROOT_MOUNTS_FILE") != NULL)
		return getenv("ZTROOT_MOUNTS_FILE");
#endif
	return "/proc/self/mounts";
}

static void load_mount_points(const char *command)
{
	const char *table = mount_table_path();
	char *line = NULL;
	size_t capacity = 0, reserved = 0;
	FILE *file = fopen(table, "r");

	if (file == NULL)
		ztroot_fail(command, "read-mounts", table);
	while (getline(&line, &capacity, file) > 0) {
		char *device = strtok(line, " ");
		char *mount_point = device != NULL ? strtok(NULL, " ") : NULL;

		if (mount_point == NULL)
			continue;
		if (mount_count == reserved) {
			reserved = reserved == 0 ? 64 : reserved * 2;
			mount_points = realloc(mount_points, reserved * sizeof(*mount_points));
			if (mount_points == NULL)
				ztroot_fail(command, "allocate", table);
		}
		unescape_mount_point(mount_point);
		mount_points[mount_count] = strdup(mount_point);
		if (mount_points[mount_count] == NULL)
			ztroot_fail(command, "allocate", table);
		mount_count++;
	}
	if (ferror(file))
		ztroot_fail(command, "read-mounts", table);
	fclose(file);
	free(line);
}
#endif

int ztroot_fd_is_mount_point(const char *command, int fd)
{
#ifdef __linux__
	static int loaded;
	char link[64], real[PATH_MAX];
	ssize_t length;

	if (!loaded) {
		load_mount_points(command);
		loaded = 1;
	}
	snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
	length = readlink(link, real, sizeof(real) - 1);
	if (length < 0)
		ztroot_fail(command, "resolve-fd", link);
	real[length] = '\0';
	for (size_t i = 0; i < mount_count; i++) {
		if (strcmp(real, mount_points[i]) == 0)
			return 1;
	}
#else
	(void)command;
	(void)fd;
#endif
	return 0;
}
