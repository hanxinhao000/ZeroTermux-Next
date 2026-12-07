[中文](0023-rootfs-export-format.md)

# 0023 Distribution environments export as rootfs-only packages

Status: Accepted, supplements [0017](0017-legacy-backup-import.en.md) and [0022](0022-download-catalog.en.md)

## Background

The original ZeroTermux export package bundles the whole Termux environment, with the distribution's rootfs embedded in Termux's `home` and started by the PRoot shipped inside the package (for example `Debian12_cli.tar.gz`: of more than twenty thousand entries, nineteen thousand are `home/Debian`). In the new app, distribution environments are run directly by the app with PRoot or chroot-ng ([0016](0016-termux-proot-runtime.en.md), [0018](0018-rootfs-runtime-choice.en.md)); there is no Termux layer, and the export package should not carry one either. 0017 left the export format for distributions to be decided; it is decided here.

## Decision

- **Exporting a Termux environment**: keeps the original structure from 0017, so the original ZeroTermux can still restore it.
- **Exporting a distribution environment**: a tar archive (`.tar.xz`; `.tar.gz` is also accepted on import) whose root holds only two entries:
  - `zerotermux-next.json`: `{"format": "zerotermux-rootfs", "schema": 1, "name": …, "distribution": …, "release": …, "arch": …, "runtime": "proot" or "chroot-ng", "createdAt": …, "appVersion": …}`;
  - `rootfs/`: the distribution's root directory.
- Packing happens inside the environment: the runtime engine runs the environment's own `tar` as a fake root, so owners, permissions and hard links in the package are what the distribution sees inside, without the helper files PRoot leaves on the device (hard-link stand-ins, `/proc` replacement files and so on). The contents of `/proc`, `/sys`, `/dev`, `/tmp` and `/run` are not packed. Whether PRoot or chroot-ng runs the environment does not change the package; the runtime can be chosen again on import.
- **Import recognizes three formats**:
  - Original backup package (0017): by default only the embedded distribution found in it is imported, as a separate distribution environment; the Termux environment in the package is optional and is imported as well when the person ticks it. An original package without an embedded distribution is imported as a Termux environment.
  - New distribution package: imported from its manifest; the name, distribution and runtime are filled in from the values recorded in the package and can be changed.
  - Plain rootfs archive (whose root directly holds `etc`, `usr` and so on, such as official images): imported as a distribution environment, with the distribution read from `etc/os-release`.
- The `format` values of rootfs items in the download site catalog (0022) correspond to these: `zerotermux-backup`, `zerotermux-rootfs`, `rootfs-tar`.

## Rationale

- A distribution's export package holds only the distribution: it is smaller, its contents are obvious, and it does not depend on any version of Termux or PRoot.
- Packing inside the environment gives the distribution's own view of its files, so importing it under another engine or on another device gives the same result.
- The Termux part of original packages was mostly packed along incidentally; importing only the distribution by default matches why people import such a package, and the Termux part can still be imported when wanted.

## Alternatives considered

- **Keep the original structure and put the distribution in Termux's home**: PRoot would have to run inside PRoot, which is slow and error-prone, and it brings along a Termux people do not need.
- **Pack the rootfs directory on the device as it is**: it would include PRoot's hard-link stand-ins and replacement files, so the file view would differ under chroot-ng or another engine.
- **Put the manifest inside the rootfs**: after extraction an extra file would appear in the distribution and get in the way of the person's system.
