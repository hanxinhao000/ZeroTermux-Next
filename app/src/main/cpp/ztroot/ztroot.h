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
 *
 * Conventions every subcommand follows:
 *  - Arguments arrive in argv, never through a shell: a path is one argument as it is.
 *  - Results go to standard output, in the format the subcommand's file documents.
 *  - Long jobs report ztroot_progress() lines on standard error:
 *
 *        PROGRESS <done> <total>
 *
 *    <total> is 0 while the job does not know it. A caller may take any change of <done>
 *    as proof that the job is alive, and drops these lines from the error text.
 *  - `--guard DIRECTORY` (repeatable) anywhere before a lone `--` is taken by main.c, not
 *    by the subcommand: before the subcommand runs, the process proves in its own mount
 *    table that nothing is mounted at or under DIRECTORY, and fails with step=mounts and
 *    errno=EBUSY otherwise. The verdict and the dangerous operation so share one process
 *    and one mount namespace.
 *  - A failure is never skipped silently: the first error ends the job with the fixed
 *    line. A subcommand that tolerates a condition (ENOENT while deleting) says so in its
 *    own file.
 */
#ifndef ZTROOT_H
#define ZTROOT_H

#include <stddef.h>
#include <sys/stat.h>

/* Only named here: ftw.h defines it for the files that walk. */
struct FTW;

/* The errno name of [number]; "E<number>" in [buffer] when the table lacks it. */
const char *ztroot_errno_name(int number, char *buffer, size_t size);

/* Prints the failure line for the current errno and exits with status 1. */
void ztroot_fail(const char *command, const char *step, const char *subject) __attribute__((noreturn));

/* "directory/name" in newly allocated memory; fails like ztroot_fail() when out of memory. */
char *ztroot_join(const char *command, const char *directory, const char *name);

/* ztroot_fail() for an errno that is not the current one. */
void ztroot_fail_errno(const char *command, const char *step, const char *subject, int number)
	__attribute__((noreturn));

/* The failure line for a condition that is no errno: [name] is printed where the errno name goes. */
void ztroot_fail_name(const char *command, const char *step, const char *name, const char *subject,
		      const char *message) __attribute__((noreturn));

/*
 * Prints `PROGRESS <done> <total>` to standard error, at most every 200 ms unless [force]
 * (the final line of a job passes true so the caller sees the last count).
 */
void ztroot_progress(unsigned long long done, unsigned long long total, int force);

/*
 * Clears the immutable and append-only bits of the regular file or directory [name] below
 * [dirfd] (ioctl FS_IOC_GETFLAGS/SETFLAGS, what chattr -i does; the device's toybox may not
 * have chattr). Symlinks, other file types and filesystems without such flags are left
 * alone; any other failure is returned as -1 with errno set. [dirfd] may be AT_FDCWD.
 */
int ztroot_clear_immutable(int dirfd, const char *name);

/*
 * The path mounts are recorded under in the mount table: realpath of [directory], or the
 * text itself when it does not exist. In newly allocated memory.
 */
char *ztroot_mount_root(const char *command, const char *directory);

/*
 * Whether [mount_point] (unescaped) is the root, below it, or an alias spelling of it: the
 * kernel records the same mount under /data/data, /data/user/0 and /data_mirror, so a mount
 * point that ends with or contains the path's last four components also counts.
 */
int ztroot_mount_matches(const char *root, const char *mount_point);

/*
 * Fails with step=mounts when the process's mount table has a mount at or under [directory].
 * [command] names the subcommand in the failure line.
 */
void ztroot_guard(const char *command, const char *directory);

/* Helpers shared by the tree-walking subcommands (tree.c). */

/*
 * nftw(FTW_PHYS) over [root] (links are not followed), also when [root] is no directory: the
 * visitor then gets that one entry. -1 with errno set when [root] cannot be read.
 */
int ztroot_walk_physical(const char *root,
			 int (*visit)(const char *, const struct stat *, int, struct FTW *));

/* ztroot_clear_immutable() on an open file or directory. */
int ztroot_clear_immutable_fd(int fd);

/*
 * The whole file [path] in newly allocated memory, NUL-terminated (one byte past [length]);
 * fails like ztroot_fail() when it cannot be read.
 */
char *ztroot_read_file(const char *command, const char *path, size_t *length);

/*
 * The start time (field 22 of /proc/<pid>/stat, in clock ticks since boot) of [pid], as the
 * text the kernel wrote, which identifies a process across pid reuse. 0, or -1 when the
 * process or /proc is not readable.
 */
int ztroot_process_start_time(long pid, char *buffer, size_t size);

/*
 * Whether the open directory [fd] is the root of a mount in the process's mount table. A bind
 * mount of the same filesystem keeps st_dev, so comparing devices cannot see it; a recursive
 * delete that goes into one removes the files of what is mounted there.
 */
int ztroot_fd_is_mount_point(const char *command, int fd);

/*
 * A SELinux label read from a reference file (context.c). [present] is 0 when the reference
 * has none, and the setters then do nothing.
 */
struct ztroot_context {
	int present;
	size_t length;
	char value[256];
};

/* Reads the label of [path] (a final symlink is not followed). */
void ztroot_context_load(const char *command, const char *path, struct ztroot_context *out);

/* Gives the open file [fd] the label; [path] names it in the failure line. */
void ztroot_context_set_fd(const char *command, int fd, const char *path, const struct ztroot_context *context);

/* Gives the entry [name] below [dirfd] the label without following it when it is a symlink. */
void ztroot_context_set_at(const char *command, int dirfd, const char *name, const char *path,
			   const struct ztroot_context *context);

/* Gives the open file [fd] the owner and the label of [reference]; the app can then delete it. */
void ztroot_hand_back_fd(const char *command, int fd, const char *path, const char *reference);

int cmd_guard(int argc, char **argv);
int cmd_rm_tree(int argc, char **argv);
int cmd_recover(int argc, char **argv);
int cmd_chown_tree(int argc, char **argv);
int cmd_apply_manifest(int argc, char **argv);
int cmd_relink(int argc, char **argv);
int cmd_ls(int argc, char **argv);
int cmd_stat(int argc, char **argv);
int cmd_resolve(int argc, char **argv);
int cmd_read(int argc, char **argv);
int cmd_write(int argc, char **argv);
int cmd_mkdir(int argc, char **argv);
int cmd_rename(int argc, char **argv);
int cmd_symlink(int argc, char **argv);
int cmd_kill_session(int argc, char **argv);
int cmd_exec_record(int argc, char **argv);
int cmd_nsexec(int argc, char **argv);
int cmd_utimes(int argc, char **argv);
int cmd_size(int argc, char **argv);
int cmd_list_sockets(int argc, char **argv);

#endif
