[中文](0018-rootfs-runtime-choice.md)

# 0018 Distribution environments can switch between PRoot and chroot-ng

Status: Accepted

## Background

[0016](0016-termux-proot-runtime.en.md) fixed termux/proot as the runtime engine. PRoot uses ptrace to intercept system calls, adding time to every program start and file access. [chroot-ng](https://github.com/sylirre/fake-chroot-ng) (repository name fake-chroot-ng) handles these calls with seccomp inside the process, without ptrace.

On an Android 15 emulator (arm64) the same Debian 13 rootfs was tested: chroot-ng started 1000 processes in 0.86 seconds (PRoot 5.7 seconds) and traversed /usr in 0.33 seconds (PRoot 3.8 seconds); apt installs, gcc compilation, and git clones all worked. But under the Termux environment clang crashed and git and dpkg errored.

## Decision

- A distribution environment (an environment rooted at a rootfs) can use PRoot or chroot-ng as its runtime, defaulting to PRoot. Native Termux and virtual machines do not offer this choice.
- The runtime is chosen on the confirmation page when creating a distribution environment; afterwards it can be switched in the environment's "Edit", whose dialog contains the name and the runtime. Both engines use the same rootfs, so switching does not move files. If the runtime is changed while the environment is running, the save button becomes "Stop and save" and the environment is stopped before switching.
- The first line of each option states "No root needed" on its own: both PRoot and chroot-ng are easily mistaken for tools that need root. The second line explains the difference: PRoot has the best compatibility but is slower; chroot-ng is much faster but some programs may not run. chroot-ng carries an "Experimental" tag.
- chroot-ng needs arm64, an actual probe on the device that passes (seccomp usable, execmem allowed by the system), and a rootfs that can run under it. When these are not met, chroot-ng is still listed but cannot be selected, and the first line states the reason: "No root needed, but your Android device is not supported" or "No root needed, but the selected environment is not supported". This is a deliberate exception to "operations that cannot be performed do not appear": let people know a faster option exists and why it cannot be used now.
- No automatic fallback: when chroot-ng fails, report it truthfully and let the user decide whether to switch back to PRoot; do not silently switch to PRoot.
- Like PRoot, chroot-ng is packaged into the APK as a native library at a pinned version compiled from source.

## Rationale

- For work heavy on file access and program starts (compiling, apt, scripts), chroot-ng is 7 to 11 times faster, a difference users can feel directly.
- Both engines run the same rootfs, hard-link handling is compatible, and the cost of switching is only restarting the environment, so users can change back at any time.
- chroot-ng is still early in development; PRoot stays the default and only those willing to try choose it, and problems can return to PRoot immediately.
- Putting it in Edit rather than the creation flow: users do not yet know the difference when creating; switching after some use is more appropriate.

## Alternatives considered

- **burrow**: also avoids ptrace and tested slightly faster than chroot-ng, but the project is newer (about a month old, single maintainer); not added for now.
- **Automatically pick the faster engine and fall back to PRoot on failure**: users would not know which engine the environment actually uses, and failures would be hard to diagnose.
- **Let Native Termux switch too**: chroot-ng cannot fully run Termux programs in tests; revisit once it supports Android programs.
