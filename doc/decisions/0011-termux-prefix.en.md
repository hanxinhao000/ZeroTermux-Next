[中文](0011-termux-prefix.md)

# 0011 Termux package prefix: rewrite to a generic prefix

Status: Superseded by [0016](0016-termux-proot-runtime.en.md)

## Background

Termux packages hard-code `/data/data/com.termux/files/usr` into binaries and scripts, so they cannot be used directly from the upstream repository once the app's package name changes. This is the main difficulty of integrating Native Termux.

## Decision

Direction: relay the upstream Termux repository, rewrite the prefix to a generic placeholder path, re-sign and publish, and replace it with the local path at install time on the device. First measure rewriting and installing with dozens of common packages.

## Rationale

Following the upstream repository avoids maintaining builds for all packages; the generic placeholder path is not bound to a package name.

## Alternatives considered

Keep the `com.termux` package name; build all packages ourselves.
