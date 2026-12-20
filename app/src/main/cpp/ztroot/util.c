#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "ztroot.h"

#define NAME(number) case number: return #number

const char *ztroot_errno_name(int number, char *buffer, size_t size)
{
	switch (number) {
	NAME(EPERM); NAME(ENOENT); NAME(ESRCH); NAME(EINTR); NAME(EIO); NAME(ENXIO);
	NAME(E2BIG); NAME(ENOEXEC); NAME(EBADF); NAME(ECHILD); NAME(EAGAIN); NAME(ENOMEM);
	NAME(EACCES); NAME(EFAULT); NAME(EBUSY); NAME(EEXIST); NAME(EXDEV); NAME(ENODEV);
	NAME(ENOTDIR); NAME(EISDIR); NAME(EINVAL); NAME(ENFILE); NAME(EMFILE); NAME(ENOTTY);
	NAME(ETXTBSY); NAME(EFBIG); NAME(ENOSPC); NAME(EROFS); NAME(EMLINK); NAME(ENAMETOOLONG);
	NAME(ENOSYS); NAME(ENOTEMPTY); NAME(ELOOP); NAME(EOVERFLOW); NAME(EOPNOTSUPP);
	NAME(ENOTSUP); NAME(EDQUOT); NAME(ESTALE);
	default:
		snprintf(buffer, size, "E%d", number);
		return buffer;
	}
}

void ztroot_fail(const char *command, const char *step, const char *subject)
{
	int number = errno;
	char name[16];

	fprintf(stderr, "ztroot-error cmd=%s step=%s errno=%s subject=%s message=%s\n",
		command, step, ztroot_errno_name(number, name, sizeof(name)), subject, strerror(number));
	exit(1);
}

char *ztroot_join(const char *command, const char *directory, const char *name)
{
	size_t size = strlen(directory) + strlen(name) + 2;
	char *path = malloc(size);

	if (path == NULL)
		ztroot_fail(command, "allocate", name);
	snprintf(path, size, "%s/%s", directory, name);
	return path;
}
