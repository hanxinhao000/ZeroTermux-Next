/*
 * The root side of `su` in a ZeroTermux-Next Termux session (doc/runtime.md, "Runtime
 * engine"), run by the Android su the launcher script termux-su.sh started:
 *
 *     libztroot.so ENVIRONMENT_DIR WORKING_DIR PATH SU [ARGUMENT...]
 *
 * It gives root the com.termux directories, which only PRoot shows to the session, in a
 * private mount namespace, then runs SU there with the caller's arguments and environment,
 * so the root shell, its HOME and options are the Android su's own, as in Termux. The
 * namespace, and its mounts, end with its last process.
 *
 * It uses system calls only: the toybox mount and unshare of old Android versions lack the
 * options this needs. Every step that fails prints what failed and exits with status 1; a
 * root shell without the directories would look like Termux and not be.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>
#ifndef ZTROOT_NO_NAMESPACE
#include <dirent.h>
#include <sched.h>
#include <sys/mount.h>
#endif

static void die(const char *step, const char *subject)
{
	fprintf(stderr, "ztroot: %s %s: %s\n", step, subject, strerror(errno));
	exit(1);
}

static char *join(const char *directory, const char *name)
{
	size_t size = strlen(directory) + strlen(name) + 2;
	char *path = malloc(size);

	if (path == NULL)
		die("allocate", name);
	snprintf(path, size, "%s/%s", directory, name);
	return path;
}

#ifndef ZTROOT_NO_NAMESPACE
#define TERMUX "/data/data/com.termux"

/* The directories of the environment and where Termux has them. */
static const struct {
	const char *source;
	const char *target;
} BINDS[] = {
	{ "usr", TERMUX "/files/usr" },
	{ "home", TERMUX "/files/home" },
	{ "apps", TERMUX "/files/apps" },
	{ "tcache", TERMUX "/cache" },
};

/* mkdir -p: every level of an absolute path. */
static void make_directories(const char *path)
{
	char partial[4096];
	size_t length = strlen(path);

	if (length >= sizeof(partial)) {
		errno = ENAMETOOLONG;
		die("create", path);
	}
	memcpy(partial, path, length + 1);
	for (size_t i = 1; i <= length; i++) {
		if (partial[i] != '/' && partial[i] != '\0')
			continue;
		partial[i] = '\0';
		if (mkdir(partial, 0755) != 0 && errno != EEXIST)
			die("create", partial);
		if (i < length)
			partial[i] = '/';
	}
}

/*
 * A new tmpfs covers /data/data and every entry the namespace showed there is bound back,
 * through a descriptor that keeps the covered directory reachable, so com.termux appears
 * neither in the real /data/data nor in the app's view of it.
 */
static void cover_data_directory(void)
{
	int fd = open("/data/data", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
	DIR *directory;
	struct dirent *entry;
	char **names = NULL;
	size_t count = 0;
	char via[64];

	if (fd < 0)
		die("open", "/data/data");
	directory = fdopendir(dup(fd));
	if (directory == NULL)
		die("list", "/data/data");
	/* The entries are read before the tmpfs hides them. */
	while ((entry = readdir(directory)) != NULL) {
		if (strcmp(entry->d_name, ".") == 0 || strcmp(entry->d_name, "..") == 0)
			continue;
		names = realloc(names, (count + 1) * sizeof(*names));
		if (names == NULL)
			die("allocate", entry->d_name);
		names[count] = strdup(entry->d_name);
		if (names[count] == NULL)
			die("allocate", entry->d_name);
		count++;
	}
	closedir(directory);

	if (mount("tmpfs", "/data/data", "tmpfs", MS_NOSUID | MS_NODEV, "mode=0751") != 0)
		die("mount tmpfs on", "/data/data");
	snprintf(via, sizeof(via), "/proc/self/fd/%d", fd);
	for (size_t i = 0; i < count; i++) {
		char *target = join("/data/data", names[i]);
		char *source = join(via, names[i]);
		struct stat info;

		if (fstatat(fd, names[i], &info, AT_SYMLINK_NOFOLLOW) != 0)
			die("stat", source);
		if (!S_ISDIR(info.st_mode)) {
			errno = ENOTDIR;
			die("bind", source);
		}
		if (mkdir(target, 0751) != 0)
			die("create", target);
		if (mount(source, target, NULL, MS_BIND | MS_REC, NULL) != 0)
			die("bind", target);
		free(target);
		free(source);
		free(names[i]);
	}
	free(names);
	close(fd);
}

static void enter_namespace(const char *environment)
{
	if (unshare(CLONE_NEWNS) != 0)
		die("unshare", "mount namespace");
	/* Nothing mounted here may reach the namespace su came from. */
	if (mount(NULL, "/", NULL, MS_REC | MS_SLAVE, NULL) != 0)
		die("make slave", "/");
	cover_data_directory();
	for (size_t i = 0; i < sizeof(BINDS) / sizeof(BINDS[0]); i++) {
		char *source = join(environment, BINDS[i].source);

		make_directories(BINDS[i].target);
		if (mount(source, BINDS[i].target, NULL, MS_BIND, NULL) != 0)
			die("bind", source);
		free(source);
	}
}
#endif

int main(int argc, char **argv)
{
	const char *environment, *directory, *path, *su;
	char *marker;
	int fd;

	if (argc < 5) {
		fprintf(stderr, "usage: ztroot ENVIRONMENT_DIR WORKING_DIR PATH SU [ARGUMENT...]\n");
		return 2;
	}
	environment = argv[1];
	directory = argv[2];
	path = argv[3];
	su = argv[4];

	/*
	 * Root can leave files in the environment that the app cannot delete; the marker tells
	 * the app to delete this environment through su.
	 */
	marker = join(environment, ".root-used");
	fd = open(marker, O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
	if (fd < 0)
		die("create", marker);
	close(fd);
	free(marker);

#ifndef ZTROOT_NO_NAMESPACE
	enter_namespace(environment);
#endif

	/*
	 * The caller's directory under the com.termux paths, where su starts the shell, as in
	 * Termux. A directory only PRoot shows does not exist for root: the shell then starts in
	 * the host directory it already is in.
	 */
	if (chdir(directory) != 0 && errno != ENOENT)
		die("enter", directory);

	/* What termux-tools gave the first su; su itself appends to PATH. */
	if (setenv("PATH", path, 1) != 0)
		die("set", "PATH");

	argv[4] = (char *)su;
	execv(su, argv + 4);
	die("run", su);
	return 1;
}
