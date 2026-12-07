[中文](0016-termux-proot-runtime.md)

# 0016 Runtime engine uses termux/proot; Termux environment keeps the official prefix

Status: Accepted, supersedes [0011](0011-termux-prefix.en.md)

## Background

Termux packages hard-code `/data/data/com.termux/files/usr` into programs and scripts, so they cannot be used directly once the app's package name changes. 0011 planned to relay the upstream repository, rewrite the prefix, re-sign, and publish, which is a large amount of work and requires maintaining a rewrite pipeline long term.

Another limit comes from Android: since Android 10, apps with targetSdk 29 or higher cannot execute programs inside their own data directory. Termux has stayed on targetSdk 28 for this reason; this project uses 35, so regardless of how the prefix is handled, programs unpacked into the data directory cannot be executed directly.

## Decision

- The runtime engine uses [termux/proot](https://github.com/termux/proot); the Termux environment and distributions (Debian, Ubuntu, etc.) share this one engine.
- PRoot, its loader, and dependency libraries are packaged into the APK as native libraries (`lib*.so`, unpacked to the native library directory at install) and executed there; programs inside environments are loaded by PRoot's loader, not executed directly. Dependency library names are rewritten at packaging time instead of using runtime symlinks to the native library directory, whose path changes after app updates.
- Termux environment: the official bootstrap package and official repository are used as-is, without rewriting. PRoot binds the app directory to `/data/data/com.termux/files/usr`, `.../files/home`, and `/data/data/com.termux/cache`, and clears the host's environment variables before entering. After installation, the second-stage script bundled with the bootstrap package runs.
- Distributions: started with a rootfs as root, with arguments following proot-distro (fake root, `--link2symlink`, `--sysvipc`, `--kill-on-exit`, binding `/dev`, `/proc`, `/sys`, `/dev/shm`, etc.); `/proc` files Android does not let apps read are replaced with fake files.
- The runtime engine sits behind the backend interface, so the interface and environment management do not depend on PRoot's concrete arguments and the engine can be replaced or extended later.
- Check remaining space before installing and importing; when it is not enough, state how much is needed and do not start.

## Rationale

Tested on an Android 15 emulator (arm64) with a standalone app at targetSdk 35:

- Executing programs directly from the data directory is rejected by the system; executing PRoot from the native library directory works, and system call acceleration is available.
- Termux environment: the official bootstrap package initializes normally and `apt update` passes signature verification. 33 common packages (git, curl, openssh, vim, tmux, python, nodejs, clang, cmake, golang, rust, openjdk, etc.) plus dependencies, 126 packages in total, all run after installation; C, Go, Rust, and Java compile and run, and npm and pip can install over the network.
- Debian 13 rootfs: `apt-get update`, installing build-essential, git, python3, etc. work normally; gcc compiles, HTTPS works, and creating a user and switching to it work.
- Keeping the official prefix means no rewrite pipeline to maintain and no divergence from the repository and upstream sync; backups from the original ZeroTermux can also be imported directly (see [0017](0017-legacy-backup-import.en.md)).

The cost is speed: PRoot intercepts system calls, adding several to tens of milliseconds per started process. Starting 1000 processes in Debian takes 5.7 seconds, slower still in the Termux environment. Pure computation is barely affected, and everyday operations like compiling a single file or installing over the network show no obvious difference; configure scripts and large builds become noticeably slower.

## Alternatives considered

- **Rewrite the prefix and republish (0011)**: can run Termux programs without PRoot, but under targetSdk 35 programs in the data directory still cannot be executed, and a rewrite and re-signing pipeline must be maintained long term.
- **Lower targetSdk to 28**: allows direct execution, but the app cannot be listed on mainstream stores and misses new system behaviors.
- **burrow, fake-chroot-ng**: handle system calls inside the process with seccomp instead of ptrace. In Debian tests, starting processes and traversing files were 7 to 23 times faster than PRoot. But both support arm64 only, are projects only months old, and cannot fully run the Termux environment (missing linker configuration, clang crashes, dpkg fails). Once they mature, they can be re-evaluated as optional engines for arm64 distributions.
- **Precompile PRoot into assets like ZeroRootfs and execute from the data directory**: relies on targetSdk 28, not applicable.
