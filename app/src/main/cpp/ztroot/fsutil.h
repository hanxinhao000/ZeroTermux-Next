/*
 * Path walking shared by the file subcommands (ls, stat, resolve, read, write, mkdir,
 * rename, symlink). A path is resolved the way the process would see it inside a chroot at
 * the root directory: an absolute symlink target restarts at the root, ".." at the root
 * stays there, and at most ZT_MAX_LINKS links are followed (ELOOP after that). Every step
 * is an openat() with O_NOFOLLOW on an already open directory, so a guest that swaps a
 * component for a link while the walk runs cannot lead it outside the root.
 */
#ifndef ZTROOT_FSUTIL_H
#define ZTROOT_FSUTIL_H

#include <limits.h>
#include <stddef.h>
#include <sys/stat.h>

#define ZT_MAX_LINKS 40

struct zt_path {
	/* The directory holding the final component; the caller closes it with zt_path_close(). */
	int dirfd;
	/* The final component below [dirfd]; "." when the path ended at a directory itself. */
	char name[NAME_MAX + 1];
	/* The resolved path of [dirfd] from the root, "/" for the root itself. */
	char guest[PATH_MAX];
};

/* Opens [root] as the directory paths resolve in; -1 with errno set on failure. */
int zt_root_open(const char *root);

/*
 * Resolves [path] (absolute, as seen from the root) into [out]. Components before the last
 * must exist and be directories after following links; the last is followed only when
 * [follow_last] and need not exist (ENOENT is the caller's to report). Returns 0, or -1 with
 * errno set (ENOENT, ENOTDIR, ELOOP, ENAMETOOLONG, ...).
 */
int zt_walk(int rootfd, const char *path, int follow_last, struct zt_path *out);

void zt_path_close(struct zt_path *path);

/* The resolved path of the final component ([guest] plus [name]) in [buffer]. */
int zt_path_guest(const struct zt_path *path, char *buffer, size_t size);

/*
 * Removes `--name VALUE` from the arguments and returns VALUE, or NULL when absent. Stops at
 * a lone "--". Calls exit(2) with a usage line when the value is missing.
 */
const char *zt_take_option(int *argc, char **argv, const char *name);

/* Removes the flag [name] from the arguments; returns 1 when it was there. */
int zt_take_flag(int *argc, char **argv, const char *name);

/* Writes the process's mount table to standard output followed by one NUL byte. */
void zt_print_mounts(const char *command);

/* Prints `<mode hex>|<size>|<mtime>` and a NUL for [st]. */
void zt_print_meta(const struct stat *st);

/*
 * For the symlink [name] below [dirfd] whose own path is [guest_path]: prints its exact
 * target and a NUL, then `1` or `0` and a NUL for whether following it from the root ends
 * at a directory (a link that cannot be followed counts as not a directory).
 */
void zt_print_link(const char *command, int rootfd, int dirfd, const char *name, const char *guest_path);

#endif
