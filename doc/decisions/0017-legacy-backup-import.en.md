[中文](0017-legacy-backup-import.md)

# 0017 Import and export are compatible with original ZeroTermux backup packages

Status: Accepted

## Background

Users of the original ZeroTermux have large numbers of backup packages containing their configured Termux environments, often with distributions installed inside. If the new import and export cannot read these packages, users have to start over.

The original backup package format: tar up `/data/data/com.termux/files` inside Termux, compressed as `.tar.gz`, `.tar.bz2`, or `.tar.xz` (earlier versions also had `.tar.Z`), named by timestamp such as `2024_05_01_12_30_00.tar.gz`, stored in shared storage under `xinhao/data/` (or `Android/data/com.termux/files/xinhao/data/`). Paths inside the package are `data/data/com.termux/files/usr/...` and `data/data/com.termux/files/home/...`. The original restore moves `usr` and `home` into the new container directory and discards the rest.

## Decision

- When importing from a local file, accept original backup packages: recognize the compression formats above, extract `usr` and `home`, and after import they become a Termux environment whose name is filled in by the user.
- When exporting a Termux environment, write the same structure (`data/data/com.termux/files/usr` and `home`) so the original ZeroTermux can also restore it. Other information the new version needs goes into a separate description file at the package root, which the original restore ignores.
- When the architecture of programs in a backup package differs from the device (for example a 32-bit arm package imported on an arm64 device), do not import; state the package's architecture and the device's architecture.
- The export format of distribution environments is decided separately and is not bound by this.

## Rationale

- [0016](0016-termux-proot-runtime.en.md) keeps the official prefix `/data/data/com.termux/files/usr` for Termux environments, so programs and hard-coded paths in original backups run without changes; the compatibility cost is only unpacking.
- Exporting uses the original structure too, so users can migrate back and forth between the old and new apps.

## To be verified

- Original users often install distributions inside Termux with tools like proot-distro; in the new version these become "PRoot running PRoot again" and need real testing; if that does not work, convert them into independent distribution environments after import.
- In very old backups the package versions are too old; whether the first `apt upgrade` after import completes smoothly.
- One device can have multiple Termux environments; "Native Termux" currently has only one in the interface and needs corresponding adjustment.
