/*
 * chown-tree ROOT [--to UID:GID | --like REFERENCE] [--context-like REFERENCE] [--xdev]
 *                 [--skip NAME] [--top-mode OCTAL] [--add-dir-mode OCTAL] [--add-file-mode OCTAL]
 *
 * Walks ROOT (an absolute path, itself included) as root in one pass and, for every entry:
 * clears the immutable and append-only bits (chown and chmod fail with EPERM on a flagged
 * file even for root, and a guest's root can flag anything), gives it the owner UID:GID
 * (lchown: a symlink is re-owned, never followed, and nothing the guest planted can steer
 * the walk outside ROOT), and ORs the add-modes into the mode of directories and regular
 * files. Special files (links, sockets, devices) only change owner.
 *
 *   --to UID:GID       the new owner; without it only modes and flags change
 *   --like REFERENCE   the owner and the SELinux label of REFERENCE (the app's own
 *                      directory), so that what root left behind belongs to the app again
 *   --context-like REFERENCE   only the label of REFERENCE, every entry of the tree
 *                      (links and special files included, like chcon -h)
 *   --xdev             do not descend into a directory on another device (the directory
 *                      itself is still re-owned, like find -xdev)
 *   --skip NAME        leave every entry called NAME, at any depth, and what is below it,
 *                      untouched (ruri's immutable .rurienv)
 *   --top-mode OCTAL   chmod ROOT to this mode before anything else changes, so a failure
 *                      later cannot strand the app outside its own rootfs
 *   --add-dir-mode / --add-file-mode OCTAL   bits ORed into directory / regular file modes
 *
 * Files are opened O_NOFOLLOW and all changes go through the descriptor, so the file that
 * was inspected is the file that changes. Standard output: `CHOWNED <entries>` once.
 * Standard error: PROGRESS <entries done> 0.
 */
#define _GNU_SOURCE
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ztroot.h"

#define MAX_DEPTH 512

struct options {
	int owner;
	uid_t uid;
	gid_t gid;
	int xdev;
	const char *skip;
	int has_top_mode;
	mode_t top_mode;
	mode_t add_dir;
	mode_t add_file;
	struct ztroot_context context;
};

static struct options opts;
static dev_t root_device;
static unsigned long long done;

static void extend(char *path, size_t length, const char *name, size_t *extended)
{
	size_t name_length = strlen(name);

	if (length + name_length + 2 > PATH_MAX)
		ztroot_fail_errno("chown-tree", "build-path", path, ENAMETOOLONG);
	path[length] = '/';
	memcpy(path + length + 1, name, name_length + 1);
	*extended = length + 1 + name_length;
}

static void change_open(int fd, struct stat *st, const char *path, mode_t add)
{
	if (ztroot_clear_immutable_fd(fd) != 0)
		ztroot_fail("chown-tree", "clear-immutable", path);
	if (opts.owner) {
		if (fchown(fd, opts.uid, opts.gid) != 0)
			ztroot_fail("chown-tree", "chown", path);
		/* chown drops setuid and setgid on regular files, so the mode is read again. */
		if (fstat(fd, st) != 0)
			ztroot_fail("chown-tree", "stat", path);
	}
	ztroot_context_set_fd("chown-tree", fd, path, &opts.context);
	if (add != 0 && (st->st_mode & add) != add) {
		if (fchmod(fd, (st->st_mode & 07777) | add) != 0)
			ztroot_fail("chown-tree", "chmod", path);
	}
}

static void visit(int parent, const char *name, char *path, size_t length, int depth);

static void walk(int fd, char *path, size_t length, int depth)
{
	DIR *dir = fdopendir(fd);
	struct dirent *entry;

	if (dir == NULL)
		ztroot_fail("chown-tree", "open", path);
	while ((entry = readdir(dir)) != NULL) {
		size_t child_length;

		if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0)
			continue;
		if (opts.skip != NULL && strcmp(entry->d_name, opts.skip) == 0)
			continue;
		extend(path, length, entry->d_name, &child_length);
		visit(dirfd(dir), entry->d_name, path, child_length, depth);
		path[length] = '\0';
	}
	closedir(dir);
}

static void visit(int parent, const char *name, char *path, size_t length, int depth)
{
	struct stat st;

	if (fstatat(parent, name, &st, AT_SYMLINK_NOFOLLOW) != 0) {
		if (errno == ENOENT)
			return;
		ztroot_fail("chown-tree", "stat", path);
	}
	if (S_ISDIR(st.st_mode) || S_ISREG(st.st_mode)) {
		int is_dir = S_ISDIR(st.st_mode);
		struct stat opened;
		int fd = openat(parent, name,
				(is_dir ? O_RDONLY | O_DIRECTORY : O_RDONLY | O_NONBLOCK | O_NOCTTY) |
				O_NOFOLLOW | O_CLOEXEC);

		if (fd < 0)
			ztroot_fail("chown-tree", "open", path);
		if (fstat(fd, &opened) != 0 || opened.st_dev != st.st_dev || opened.st_ino != st.st_ino)
			ztroot_fail_errno("chown-tree", "open", path, ESTALE);
		if (depth == 0 && opts.has_top_mode) {
			if (ztroot_clear_immutable_fd(fd) != 0)
				ztroot_fail("chown-tree", "clear-immutable", path);
			if (fchmod(fd, opts.top_mode) != 0)
				ztroot_fail("chown-tree", "chmod", path);
		}
		change_open(fd, &opened, path, is_dir ? opts.add_dir : opts.add_file);
		done++;
		ztroot_progress(done, 0, 0);
		if (is_dir && !(opts.xdev && opened.st_dev != root_device)) {
			if (depth >= MAX_DEPTH)
				ztroot_fail_errno("chown-tree", "depth", path, ENAMETOOLONG);
			walk(fd, path, length, depth + 1);
		} else {
			close(fd);
		}
	} else {
		if (opts.owner && fchownat(parent, name, opts.uid, opts.gid, AT_SYMLINK_NOFOLLOW) != 0)
			ztroot_fail("chown-tree", "chown", path);
		ztroot_context_set_at("chown-tree", parent, name, path, &opts.context);
		done++;
		ztroot_progress(done, 0, 0);
	}
}

static mode_t parse_mode(const char *option, const char *text)
{
	char *end;
	unsigned long value = strtoul(text, &end, 8);

	if (*text == '\0' || *end != '\0' || value > 07777)
		ztroot_fail_errno("chown-tree", option, text, EINVAL);
	return (mode_t)value;
}

static void parse_owner(const char *text)
{
	char *end;
	unsigned long user = strtoul(text, &end, 10);
	unsigned long group;

	if (end == text || *end != ':' || user > 0xfffffffeUL)
		ztroot_fail_errno("chown-tree", "--to", text, EINVAL);
	text = end + 1;
	group = strtoul(text, &end, 10);
	if (end == text || *end != '\0' || group > 0xfffffffeUL)
		ztroot_fail_errno("chown-tree", "--to", text, EINVAL);
	opts.owner = 1;
	opts.uid = (uid_t)user;
	opts.gid = (gid_t)group;
}

static void parse_like(const char *reference, int with_owner)
{
	struct stat st;

	if (with_owner) {
		if (stat(reference, &st) != 0)
			ztroot_fail("chown-tree", "stat-reference", reference);
		opts.owner = 1;
		opts.uid = st.st_uid;
		opts.gid = st.st_gid;
	}
	ztroot_context_load("chown-tree", reference, &opts.context);
}

int cmd_chown_tree(int argc, char **argv)
{
	const char *root = NULL;
	char path[PATH_MAX];
	size_t length;
	struct stat st;

	memset(&opts, 0, sizeof(opts));
	done = 0;
	for (int i = 1; i < argc; i++) {
		const char *value = i + 1 < argc ? argv[i + 1] : NULL;

		if (strcmp(argv[i], "--xdev") == 0) {
			opts.xdev = 1;
		} else if (value != NULL && strcmp(argv[i], "--to") == 0) {
			parse_owner(value);
			i++;
		} else if (value != NULL && strcmp(argv[i], "--like") == 0) {
			parse_like(value, 1);
			i++;
		} else if (value != NULL && strcmp(argv[i], "--context-like") == 0) {
			parse_like(value, 0);
			i++;
		} else if (value != NULL && strcmp(argv[i], "--skip") == 0) {
			opts.skip = value;
			i++;
		} else if (value != NULL && strcmp(argv[i], "--top-mode") == 0) {
			opts.has_top_mode = 1;
			opts.top_mode = parse_mode("--top-mode", value);
			i++;
		} else if (value != NULL && strcmp(argv[i], "--add-dir-mode") == 0) {
			opts.add_dir = parse_mode("--add-dir-mode", value);
			i++;
		} else if (value != NULL && strcmp(argv[i], "--add-file-mode") == 0) {
			opts.add_file = parse_mode("--add-file-mode", value);
			i++;
		} else if (root == NULL && argv[i][0] == '/') {
			root = argv[i];
		} else {
			fprintf(stderr, "usage: ztroot chown-tree ROOT [--to UID:GID | --like REFERENCE] "
				"[--context-like REFERENCE] [--xdev] [--skip NAME] "
				"[--top-mode OCTAL] [--add-dir-mode OCTAL] [--add-file-mode OCTAL]\n");
			return 2;
		}
	}
	if (root == NULL) {
		fprintf(stderr, "usage: ztroot chown-tree ROOT [options]\n");
		return 2;
	}
	length = strlen(root);
	if (length >= PATH_MAX)
		ztroot_fail_errno("chown-tree", "check-path", root, ENAMETOOLONG);
	memcpy(path, root, length + 1);
	while (length > 1 && path[length - 1] == '/')
		path[--length] = '\0';
	if (strcmp(path, "/") == 0)
		ztroot_fail_errno("chown-tree", "check-path", root, EINVAL);
	if (lstat(path, &st) != 0)
		ztroot_fail("chown-tree", "stat", path);
	root_device = st.st_dev;
	visit(AT_FDCWD, path, path, length, 0);
	ztroot_progress(done, 0, 1);
	printf("CHOWNED %llu\n", done);
	return 0;
}
