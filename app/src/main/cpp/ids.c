/*
 * Android-side process credentials for guest /etc/group setup.
 *
 * nativeUserName answers the pw_name libc resolves for the real uid
 * ("u0_a208" and friends); nativeGroupIds answers every group id the
 * process belongs to — primary first, then the supplementary set —
 * paired with the name getgrgid resolves, as "<gid>\t<name>" strings.
 * Ids libc cannot name are left out: /etc/group has no name to give
 * them either.
 *
 * Only arm64-v8a and x86_64 are built (see abiFilters in build.gradle.kts).
 */
#include <jni.h>

#include <errno.h>
#include <grp.h>
#include <pwd.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/types.h>
#include <unistd.h>

#define SCRATCH_MIN 256
#define SCRATCH_MAX 65536

/* Doubles [capacity] until it reaches SCRATCH_MAX; -1 when realloc fails. */
static int grow_scratch(char **buffer, size_t *capacity)
{
    if (*capacity >= SCRATCH_MAX)
        return -1;
    size_t grown = *capacity * 2;
    char *next = realloc(*buffer, grown);
    if (next == NULL)
        return -1;
    *buffer = next;
    *capacity = grown;
    return 0;
}

JNIEXPORT jstring JNICALL
Java_dev_zerotermux_environment_data_AndroidGroups_nativeUserName(
    JNIEnv *env, jclass clazz)
{
    struct passwd pwd;
    struct passwd *entry = NULL;
    size_t capacity = SCRATCH_MIN;
    char *buffer = malloc(capacity);
    if (buffer == NULL)
        return NULL;

    int status;
    for (;;) {
        status = getpwuid_r(getuid(), &pwd, buffer, capacity, &entry);
        if (status != ERANGE || grow_scratch(&buffer, &capacity) != 0)
            break;
    }

    jstring name = NULL;
    if (status == 0 && entry != NULL && entry->pw_name != NULL)
        name = (*env)->NewStringUTF(env, entry->pw_name);
    free(buffer);
    return name;
}

/* The group's name as a fresh string, or NULL when libc has none. */
static char *group_name(gid_t gid)
{
    struct group grp;
    struct group *entry = NULL;
    size_t capacity = SCRATCH_MIN;
    char *buffer = malloc(capacity);
    if (buffer == NULL)
        return NULL;

    int status;
    for (;;) {
        status = getgrgid_r(gid, &grp, buffer, capacity, &entry);
        if (status != ERANGE || grow_scratch(&buffer, &capacity) != 0)
            break;
    }

    char *name = NULL;
    if (status == 0 && entry != NULL && entry->gr_name != NULL && entry->gr_name[0] != '\0')
        name = strdup(entry->gr_name);
    free(buffer);
    return name;
}

JNIEXPORT jobjectArray JNICALL
Java_dev_zerotermux_environment_data_AndroidGroups_nativeGroupIds(
    JNIEnv *env, jclass clazz)
{
    /* The supplementary set, with the scratch buffer grown until getgroups
     * accepts it; a failed call still leaves the primary gid to report. */
    size_t capacity = 32;
    gid_t *supplementary = NULL;
    int count = -1;
    for (;;) {
        supplementary = realloc(supplementary, capacity * sizeof(gid_t));
        if (supplementary == NULL)
            return NULL;
        errno = 0;
        count = getgroups((int) capacity, supplementary);
        if (count >= 0 || errno != EINVAL || capacity >= 4096)
            break;
        capacity *= 2;
    }
    if (count < 0)
        count = 0;

    /* Primary gid first, then supplementary, each id once. */
    gid_t *all = malloc(((size_t) count + 1) * sizeof(gid_t));
    if (all == NULL) {
        free(supplementary);
        return NULL;
    }
    int unique = 0;
    all[unique++] = getgid();
    for (int i = 0; i < count; i++) {
        gid_t candidate = supplementary[i];
        int seen = 0;
        for (int j = 0; j < unique; j++) {
            if (all[j] == candidate) {
                seen = 1;
                break;
            }
        }
        if (!seen)
            all[unique++] = candidate;
    }
    free(supplementary);

    char **names = calloc((size_t) unique, sizeof(char *));
    if (names == NULL) {
        free(all);
        return NULL;
    }
    int named = 0;
    for (int i = 0; i < unique; i++) {
        names[i] = group_name(all[i]);
        if (names[i] != NULL)
            named++;
    }

    jclass stringClass = (*env)->FindClass(env, "java/lang/String");
    jobjectArray result = (*env)->NewObjectArray(env, named, stringClass, NULL);
    if (result == NULL) {
        for (int i = 0; i < unique; i++) free(names[i]);
        free(names);
        free(all);
        return NULL;
    }
    int slot = 0;
    for (int i = 0; i < unique; i++) {
        if (names[i] == NULL)
            continue;
        char line[64 + 256];
        int length = snprintf(line, sizeof(line), "%d\t%s", (int) all[i], names[i]);
        if (length > 0 && (size_t) length < sizeof(line)) {
            jstring item = (*env)->NewStringUTF(env, line);
            if (item != NULL) {
                (*env)->SetObjectArrayElement(env, result, slot++, item);
                (*env)->DeleteLocalRef(env, item);
            }
        }
        free(names[i]);
    }
    free(names);
    free(all);
    return result;
}
