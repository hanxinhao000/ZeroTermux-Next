/*
 * SELinux labels (the security.selinux attribute) for the subcommands that hand files back
 * to the app. The device's chcon is a toybox applet whose options differ between versions;
 * the attribute is the same on all of them, so it is read and written directly.
 *
 * A reference without a label (a kernel or filesystem without SELinux) means there is
 * nothing to copy: the label is skipped, not invented. Every other failure ends the job.
 *
 * Host tests (-DZTROOT_HOST_TEST) cannot set a label, so two variables replace the system
 * calls: ZTROOT_FAKE_CONTEXT is the label every reference reads as, and ZTROOT_CONTEXT_LOG
 * a file that gets one `<path>\t<label>` line per label that would have been set.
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

#ifdef __linux__
#include <sys/xattr.h>
#endif

#include "ztroot.h"

#define SELINUX_ATTRIBUTE "security.selinux"

void ztroot_context_load(const char *command, const char *path, struct ztroot_context *out)
{
	struct stat st;

	out->present = 0;
	out->length = 0;
	/* The reference has to exist, with or without a label. */
	if (lstat(path, &st) != 0)
		ztroot_fail(command, "read-context", path);
#ifdef ZTROOT_HOST_TEST
	{
		const char *fake = getenv("ZTROOT_FAKE_CONTEXT");

		if (fake != NULL) {
			out->length = strlen(fake) + 1;
			if (out->length > sizeof(out->value))
				ztroot_fail_errno(command, "read-context", path, ERANGE);
			memcpy(out->value, fake, out->length);
			out->present = 1;
			return;
		}
	}
#endif
#ifdef __linux__
	{
		ssize_t length = lgetxattr(path, SELINUX_ATTRIBUTE, out->value, sizeof(out->value));

		if (length < 0) {
			if (errno == ENODATA || errno == ENOTSUP || errno == EOPNOTSUPP || errno == ENOSYS)
				return;
			ztroot_fail(command, "read-context", path);
		}
		out->length = (size_t)length;
		out->present = length > 0;
	}
#else
	(void)command;
	(void)path;
#endif
}

#ifdef ZTROOT_HOST_TEST
/* Whether the call was replaced by a log line. */
static int log_context(const char *command, const char *path, const struct ztroot_context *context)
{
	const char *log = getenv("ZTROOT_CONTEXT_LOG");
	FILE *file;

	if (log == NULL)
		return 0;
	file = fopen(log, "a");
	if (file == NULL)
		ztroot_fail(command, "log-context", log);
	fprintf(file, "%s\t%s\n", path, context->value);
	fclose(file);
	return 1;
}
#endif

void ztroot_context_set_fd(const char *command, int fd, const char *path, const struct ztroot_context *context)
{
	if (!context->present)
		return;
#ifdef ZTROOT_HOST_TEST
	if (log_context(command, path, context))
		return;
#endif
#ifdef __linux__
	if (fsetxattr(fd, SELINUX_ATTRIBUTE, context->value, context->length, 0) != 0)
		ztroot_fail(command, "relabel", path);
#else
	(void)fd;
	ztroot_fail_errno(command, "relabel", path, ENOSYS);
#endif
}

void ztroot_context_set_at(const char *command, int dirfd, const char *name, const char *path,
			   const struct ztroot_context *context)
{
	if (!context->present)
		return;
#ifdef ZTROOT_HOST_TEST
	if (log_context(command, path, context))
		return;
#endif
#ifdef __linux__
	{
		/* The entry itself, never what a symlink points at: lsetxattr on the parent's /proc entry. */
		char through[PATH_MAX];

		if (snprintf(through, sizeof(through), "/proc/self/fd/%d/%s", dirfd, name) >= (int)sizeof(through))
			ztroot_fail_errno(command, "relabel", path, ENAMETOOLONG);
		if (lsetxattr(through, SELINUX_ATTRIBUTE, context->value, context->length, 0) != 0)
			ztroot_fail(command, "relabel", path);
	}
#else
	(void)dirfd;
	(void)name;
	ztroot_fail_errno(command, "relabel", path, ENOSYS);
#endif
}

void ztroot_hand_back_fd(const char *command, int fd, const char *path, const char *reference)
{
	struct stat st;
	struct ztroot_context context;

	if (stat(reference, &st) != 0)
		ztroot_fail(command, "stat-reference", reference);
	if (fchown(fd, st.st_uid, st.st_gid) != 0)
		ztroot_fail(command, "chown", path);
	ztroot_context_load(command, reference, &context);
	ztroot_context_set_fd(command, fd, path, &context);
}
