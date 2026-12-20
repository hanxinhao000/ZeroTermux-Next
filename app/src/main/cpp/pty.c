/*
 * Local pseudo-terminal for terminal sessions.
 *
 * nativeSpawn opens a kernel pty, forks, and execve()s the LaunchSpec
 * executable inside the child with the slave side as stdin/stdout/stderr
 * and the controlling terminal. The parent gets the master fd back and the
 * child pid through pidOut. A CLOEXEC pipe reports execve() failures back
 * so spawn errors surface as exceptions instead of a dead shell.
 *
 * Only arm64-v8a is built (see abiFilters in build.gradle.kts).
 */
#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/syscall.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#ifndef NSIG
#define NSIG 65
#endif

#if !defined(__aarch64__)
#error "the spawn child resets signals with arm64 kernel calls; add the layout of another ABI before building it"
#endif

/* Copies a jbyteArray into a malloc'd NUL-terminated buffer; NULL on failure. */
static char *jbytes_to_cstr(JNIEnv *env, jbyteArray array) {
    if (array == NULL) return NULL; /* also covers a pending JNI exception */
    jsize length = (*env)->GetArrayLength(env, array);
    char *out = malloc((size_t)length + 1);
    if (out == NULL) return NULL;
    if (length > 0) {
        (*env)->GetByteArrayRegion(env, array, 0, length, (jbyte *)out);
        if ((*env)->ExceptionCheck(env)) {
            free(out);
            return NULL;
        }
    }
    out[length] = '\0';
    return out;
}

static void free_launch(char *path, char **argv, int argc, char **envp, int envc,
                        char *cwd) {
    if (argv != NULL) {
        for (int i = 0; i < argc; i++) free(argv[i]);
        free(argv);
    }
    if (envp != NULL) {
        for (int i = 0; i < envc; i++) free(envp[i]);
        free(envp);
    }
    free(path);
    free(cwd);
}

/*
 * The forked child resets signal dispositions and the mask with the kernel calls, not with
 * sigaction() and sigprocmask(): ART's libsigchain wraps those two in this process, and
 * when the child asks for SIGSEGV back at SIG_DFL it logs an error with a full stack
 * unwind ("Setting SIGSEGV to SIG_DFL"). A forked child is one thread of a multi-threaded
 * process, where an unwind may take a lock another thread held at fork time; it also cost
 * every spawn some 45 ms and put a crash-looking trace in the log. Only arm64 is built, and
 * its kernel sigaction has no restorer field.
 */
struct zt_kernel_sigaction {
    void *handler;
    unsigned long flags;
    unsigned long mask;
};

static void child_reset_signal(int sig) {
    struct zt_kernel_sigaction action = { NULL, 0, 0 }; /* SIG_DFL, no flags, nothing blocked */
    syscall(__NR_rt_sigaction, sig, &action, NULL, sizeof(unsigned long));
}

static void child_clear_signal_mask(void) {
    unsigned long empty = 0;
    syscall(__NR_rt_sigprocmask, SIG_SETMASK, &empty, NULL, sizeof(unsigned long));
}

JNIEXPORT jint JNICALL
Java_dev_zerotermux_terminal_data_PtyProcess_nativeSpawn(
    JNIEnv *env, jclass clazz,
    jbyteArray executable, jobjectArray arguments, jobjectArray environment,
    jbyteArray workingDirectory, jint rows, jint columns,
    jint widthPixels, jint heightPixels, jintArray pidOut) {
    char *path = NULL;
    char *cwd = NULL;
    char **argv = NULL;
    char **envp = NULL;
    int master = -1;
    int err_pipe[2] = { -1, -1 };
    pid_t pid = -1;
    jint result = -ENOMEM;
    int saved_errno = 0;

    path = jbytes_to_cstr(env, executable);
    cwd = jbytes_to_cstr(env, workingDirectory);
    if (path == NULL || cwd == NULL) goto fail;
    jsize argc = (*env)->GetArrayLength(env, arguments);
    jsize envc = (*env)->GetArrayLength(env, environment);

    /* argv arrives complete: argv[0] is the executable path, then the guest
       program and its arguments, exactly as LaunchSpec lists them. */
    argv = calloc((size_t)argc + 1, sizeof(char *));
    envp = calloc((size_t)envc + 1, sizeof(char *));
    if (argv == NULL || envp == NULL) goto fail;
    for (jsize i = 0; i < argc; i++) {
        jbyteArray element = (jbyteArray)(*env)->GetObjectArrayElement(env, arguments, i);
        argv[i] = jbytes_to_cstr(env, element);
        (*env)->DeleteLocalRef(env, element);
        if (argv[i] == NULL) goto fail;
    }
    for (jsize i = 0; i < envc; i++) {
        jbyteArray element = (jbyteArray)(*env)->GetObjectArrayElement(env, environment, i);
        envp[i] = jbytes_to_cstr(env, element);
        (*env)->DeleteLocalRef(env, element);
        if (envp[i] == NULL) goto fail;
    }

    master = posix_openpt(O_RDWR | O_NOCTTY);
    if (master < 0) { saved_errno = errno; goto fail; }
    if (grantpt(master) != 0 || unlockpt(master) != 0) { saved_errno = errno; goto fail; }
    char slave_name[128];
    if (ptsname_r(master, slave_name, sizeof(slave_name)) != 0) { saved_errno = errno; goto fail; }

    /* The initial window size; later resizes come through nativeSetWindowSize. */
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)rows;
    ws.ws_col = (unsigned short)columns;
    ws.ws_xpixel = (unsigned short)widthPixels;
    ws.ws_ypixel = (unsigned short)heightPixels;
    if (ioctl(master, TIOCSWINSZ, &ws) != 0) { saved_errno = errno; goto fail; }
#ifdef IUTF8
    ioctl(master, IUTF8, 1); /* best effort: the line discipline speaks UTF-8 */
#endif
    /* The Kotlin side polls with a timeout and retries writes on EAGAIN, so
       the master must never block inside a syscall. */
    int flags = fcntl(master, F_GETFL, 0);
    if (flags < 0 || fcntl(master, F_SETFL, flags | O_NONBLOCK) != 0) {
        saved_errno = errno;
        goto fail;
    }

    /* CLOEXEC on both ends: a successful execve closes the child's write end,
       which the parent reads as EOF; a failed execve reports errno through it. */
    if (pipe(err_pipe) != 0) { saved_errno = errno; goto fail; }
    if (fcntl(err_pipe[0], F_SETFD, FD_CLOEXEC) != 0 ||
        fcntl(err_pipe[1], F_SETFD, FD_CLOEXEC) != 0) {
        saved_errno = errno;
        goto fail;
    }

    pid = fork();
    if (pid < 0) { saved_errno = errno; goto fail; }

    if (pid == 0) {
        /* Child: becomes the session leader, takes the slave as controlling
           terminal on 0/1/2, then execve()s. Never returns. */
        int child_errno = -1;

        /* The JVM ignores SIGPIPE and may block signals or install handlers;
           an exec'd program must start from default dispositions and mask. */
        for (int sig = 1; sig < NSIG; sig++) child_reset_signal(sig);
        child_clear_signal_mask();

        if (setsid() < 0) {
            child_errno = errno;
        } else {
            int slave = open(slave_name, O_RDWR); /* first tty open: becomes ctty */
            if (slave < 0) {
                child_errno = errno;
            } else {
                dup2(slave, STDIN_FILENO);
                dup2(slave, STDOUT_FILENO);
                dup2(slave, STDERR_FILENO);
                if (slave > STDERR_FILENO) close(slave);
                /* Drop every inherited descriptor except the error pipe. */
                long max_fd = sysconf(_SC_OPEN_MAX);
                int limit = (max_fd > 0 && max_fd < 1048576) ? (int)max_fd : 65536;
                for (int fd = STDERR_FILENO + 1; fd < limit; fd++) {
                    if (fd != err_pipe[1]) close(fd);
                }
                if (chdir(cwd) != 0) child_errno = errno;
            }
        }
        if (child_errno < 0) {
            execve(path, argv, envp);
            child_errno = errno;
        }
        if (err_pipe[1] >= 0) {
            ssize_t ignored = write(err_pipe[1], &child_errno, sizeof(child_errno));
            (void)ignored;
        }
        _exit(127);
    }

    /* Parent: find out whether execve succeeded. */
    close(err_pipe[1]);
    err_pipe[1] = -1;
    int child_errno = 0;
    int read_errno = 0;
    size_t got = 0;
    while (got < sizeof(child_errno)) {
        ssize_t r = read(err_pipe[0], (char *)&child_errno + got, sizeof(child_errno) - got);
        if (r == 0) break; /* EOF: execve succeeded (or the child died pre-exec) */
        if (r < 0) {
            if (errno == EINTR) continue;
            read_errno = errno;
            break;
        }
        got += (size_t)r;
    }
    close(err_pipe[0]);
    err_pipe[0] = -1;

    if (got == sizeof(child_errno)) {
        /* execve failed; the child already wrote errno and is exiting. */
        int status;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
        pid = -1;
        result = child_errno > 0 ? -child_errno : -EIO;
        goto fail;
    }
    if (read_errno != 0) {
        /* Cannot learn the outcome; kill the child rather than leak it. */
        int status;
        kill(pid, SIGKILL);
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
        pid = -1;
        result = -read_errno;
        goto fail;
    }

    free_launch(path, argv, (int)argc, envp, (int)envc, cwd);
    jint jp = (jint)pid;
    (*env)->SetIntArrayRegion(env, pidOut, 0, 1, &jp);
    return master;

fail:
    if (result == -ENOMEM && saved_errno != 0) result = -saved_errno;
    if (master >= 0) {
        close(master);
        master = -1;
    }
    if (err_pipe[0] >= 0) close(err_pipe[0]);
    if (err_pipe[1] >= 0) close(err_pipe[1]);
    if (pid > 0) {
        int status;
        kill(pid, SIGKILL);
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {}
    }
    free_launch(path, argv, (int)argc, envp, (int)envc, cwd);
    return result;
}

/* Blocks until [pid] exits and returns the raw waitpid(2) status, or -1. */
JNIEXPORT jint JNICALL
Java_dev_zerotermux_terminal_data_PtyProcess_nativeWaitPid(
    JNIEnv *env, jclass clazz, jint pid) {
    int status = 0;
    pid_t result;
    do {
        result = waitpid((pid_t)pid, &status, 0);
    } while (result < 0 && errno == EINTR);
    if (result < 0) return -1;
    return status;
}

/* kill(2); returns 0 or the errno. */
JNIEXPORT jint JNICALL
Java_dev_zerotermux_terminal_data_PtyProcess_nativeKill(
    JNIEnv *env, jclass clazz, jint pid, jint signal) {
    if (kill((pid_t)pid, (int)signal) != 0) return errno;
    return 0;
}

/* ioctl(TIOCSWINSZ) on the pty master; returns 0 or the errno. */
JNIEXPORT jint JNICALL
Java_dev_zerotermux_terminal_data_PtyProcess_nativeSetWindowSize(
    JNIEnv *env, jclass clazz, jint fd, jint rows, jint columns,
    jint widthPixels, jint heightPixels) {
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)rows;
    ws.ws_col = (unsigned short)columns;
    ws.ws_xpixel = (unsigned short)widthPixels;
    ws.ws_ypixel = (unsigned short)heightPixels;
    if (ioctl((int)fd, TIOCSWINSZ, &ws) != 0) return errno;
    return 0;
}

/* close(2); returns 0 or the errno. Only used to undo adoptFd on failure. */
JNIEXPORT jint JNICALL
Java_dev_zerotermux_terminal_data_PtyProcess_nativeClose(
    JNIEnv *env, jclass clazz, jint fd) {
    if (close((int)fd) != 0) return errno;
    return 0;
}
