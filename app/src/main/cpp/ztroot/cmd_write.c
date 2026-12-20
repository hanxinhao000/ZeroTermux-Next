/*
 * write [--root ROOTFS] [--like REFERENCE] [--from FILE] [--exec] PATH
 *
 * Replaces PATH (as seen from ROOTFS, default "/") with new content so a reader sees the old
 * file or the new one, never a mix: the content goes to a temporary file in the same
 * directory, is flushed, takes its attributes, and is renamed over PATH (a final symlink is
 * replaced, not followed). PATH may be new; its parent must exist (ENOENT) and PATH must not
 * be a directory (EISDIR). On any failure the temporary file is removed.
 *
 * Content comes from FILE (a path on the device, read as it is) or, without --from, from
 * standard input in frames: after the program prints `READY` and a newline on standard
 * output, the caller sends <4-byte big-endian length><bytes> chunks and ends with a chunk of
 * length 0. Input that ends before that chunk (the caller died) fails with EIO and leaves
 * PATH untouched, so an interrupted upload never replaces the file.
 *
 * Attributes: with --like REFERENCE (a path as seen from ROOTFS, a final symlink followed)
 * the file gets REFERENCE's owner and permission bits, which is how a passwd file keeps its
 * root-owned mode while being rewritten. Without it the mode is 0644 (0744 with --exec) and
 * the owner is the parent directory's on the device itself (best effort: filesystems such
 * as the shared storage refuse chown) or root with --root.
 */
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

static int temporary_dirfd = -1;
static char temporary_name[64];

/* Removes the temporary file, then reports the failure the way ztroot_fail does. */
static void die(const char *step, const char *subject, int number) __attribute__((noreturn));

static void die(const char *step, const char *subject, int number)
{
	if (temporary_dirfd >= 0)
		unlinkat(temporary_dirfd, temporary_name, 0);
	ztroot_fail_errno("write", step, subject, number);
}

static void write_all(int fd, const char *data, size_t size, const char *subject)
{
	while (size > 0) {
		ssize_t put = write(fd, data, size);

		if (put < 0) {
			if (errno == EINTR)
				continue;
			die("write", subject, errno);
		}
		data += put;
		size -= (size_t)put;
	}
}

/* Reads exactly [size] bytes of standard input; returns 0 at a clean end before the first byte, -1 on a short read. */
static int read_exact(char *buffer, size_t size)
{
	size_t have = 0;

	while (have < size) {
		ssize_t count = read(STDIN_FILENO, buffer + have, size - have);

		if (count < 0) {
			if (errno == EINTR)
				continue;
			die("read", "stdin", errno);
		}
		if (count == 0)
			return have == 0 ? 0 : -1;
		have += (size_t)count;
	}
	return 1;
}

static void copy_framed(int out, const char *subject)
{
	static char chunk[65536];

	for (;;) {
		unsigned char header[4];
		unsigned long length;
		int got = read_exact((char *)header, sizeof(header));

		if (got <= 0)
			die("read", "stdin", EIO);
		length = ((unsigned long)header[0] << 24) | ((unsigned long)header[1] << 16) |
			 ((unsigned long)header[2] << 8) | header[3];
		if (length == 0)
			return;
		while (length > 0) {
			size_t part = length < sizeof(chunk) ? length : sizeof(chunk);

			if (read_exact(chunk, part) != 1)
				die("read", "stdin", EIO);
			write_all(out, chunk, part, subject);
			length -= part;
		}
	}
}

static void copy_file(int out, const char *source, const char *subject)
{
	static char chunk[65536];
	int in = open(source, O_RDONLY | O_CLOEXEC);

	if (in < 0)
		die("open-source", source, errno);
	for (;;) {
		ssize_t count = read(in, chunk, sizeof(chunk));

		if (count < 0) {
			if (errno == EINTR)
				continue;
			die("read", source, errno);
		}
		if (count == 0)
			break;
		write_all(out, chunk, (size_t)count, subject);
	}
	close(in);
}

/* Ownership the shared storage and other non-POSIX filesystems cannot take is not an error. */
static int unsupported(int number)
{
	return number == EPERM || number == EINVAL || number == EOPNOTSUPP || number == ENOSYS;
}

int cmd_write(int argc, char **argv)
{
	const char *root = zt_take_option(&argc, argv, "--root");
	const char *like = zt_take_option(&argc, argv, "--like");
	const char *from = zt_take_option(&argc, argv, "--from");
	int executable = zt_take_flag(&argc, argv, "--exec");
	struct zt_path where;
	struct stat target, reference, parent;
	char token[48];
	int rootfd, fd;
	mode_t mode = executable ? 0744 : 0644;
	uid_t uid;
	gid_t gid;
	int chown_required;

	if (argc != 2) {
		fprintf(stderr, "usage: ztroot write [--root ROOTFS] [--like REFERENCE] [--from FILE] [--exec] PATH\n");
		return 2;
	}
	rootfd = zt_root_open(root != NULL ? root : "/");
	if (rootfd < 0)
		ztroot_fail("write", "open-root", root != NULL ? root : "/");
	if (zt_walk(rootfd, argv[1], 0, &where) != 0)
		ztroot_fail("write", "resolve", argv[1]);
	if (strcmp(where.name, ".") == 0)
		ztroot_fail_errno("write", "check-target", argv[1], EISDIR);
	if (fstatat(where.dirfd, where.name, &target, AT_SYMLINK_NOFOLLOW) == 0) {
		if (S_ISDIR(target.st_mode))
			ztroot_fail_errno("write", "check-target", argv[1], EISDIR);
	} else if (errno != ENOENT) {
		ztroot_fail("write", "check-target", argv[1]);
	}

	if (like != NULL) {
		struct zt_path reference_path;

		if (zt_walk(rootfd, like, 1, &reference_path) != 0)
			ztroot_fail("write", "resolve-reference", like);
		if (fstatat(reference_path.dirfd, reference_path.name, &reference, AT_SYMLINK_NOFOLLOW) != 0)
			ztroot_fail("write", "stat-reference", like);
		zt_path_close(&reference_path);
		uid = reference.st_uid;
		gid = reference.st_gid;
		mode = reference.st_mode & 07777;
		chown_required = 1;
	} else if (root != NULL) {
		uid = 0;
		gid = 0;
		chown_required = 1;
	} else {
		if (fstat(where.dirfd, &parent) != 0)
			ztroot_fail("write", "stat-parent", argv[1]);
		uid = parent.st_uid;
		gid = parent.st_gid;
		chown_required = 0;
	}

	snprintf(token, sizeof(token), ".zt-tmp-%ld", (long)getpid());
	fd = openat(where.dirfd, token, O_WRONLY | O_CREAT | O_EXCL | O_NOFOLLOW | O_CLOEXEC, 0600);
	if (fd < 0)
		ztroot_fail("write", "create-temporary", argv[1]);
	temporary_dirfd = where.dirfd;
	snprintf(temporary_name, sizeof(temporary_name), "%s", token);

	if (from != NULL) {
		copy_file(fd, from, argv[1]);
	} else {
		fputs("READY\n", stdout);
		if (fflush(stdout) != 0)
			die("write", "stdout", errno);
		copy_framed(fd, argv[1]);
	}
	if (fchown(fd, uid, gid) != 0 && (chown_required || !unsupported(errno)))
		die("chown", argv[1], errno);
	if (fchmod(fd, mode) != 0)
		die("chmod", argv[1], errno);
	if (fsync(fd) != 0 && errno != EINVAL && errno != EROFS)
		die("sync", argv[1], errno);
	if (close(fd) != 0)
		die("close", argv[1], errno);
	if (renameat(where.dirfd, token, where.dirfd, where.name) != 0)
		die("rename", argv[1], errno);
	return 0;
}
