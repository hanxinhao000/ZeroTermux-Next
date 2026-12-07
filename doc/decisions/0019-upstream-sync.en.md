[中文](0019-upstream-sync.md)

# 0019 All upstreams are registered in one place; sync updates follow a fixed process

Status: Accepted

## Background

The project depends on more and more upstreams: termux/proot and its dependency libraries, chroot-ng, the official Termux bootstrap package, distribution rootfs images, and later terminal- and SSH-related libraries. Every upstream updates, and some delete old versions (the official Termux repository usually keeps only the latest version of each package, so pinned old-version URLs stop working). If the sync method lives only in someone's memory, the project cannot do without that person.

## Decision

- `upstream/` at the repository root registers every upstream, one file per upstream: source URL, currently pinned version and checksums, license, its use in this project, sync commands, verification method, and known special cases.
- Sync has a single entry point: `tools/upstream.py`. `check` lists which upstreams have new versions, `update <name>` updates the pinned information and regenerates artifacts, and `verify <name>` runs the verification registered for that upstream. All commands use only the Python 3 standard library and need nothing extra installed.
- `doc/upstreams.md` describes the sync process: from running `check` to updating, verifying, committing, and real-device testing, with the command and judgment criteria written for each step. Following this document, anyone can have an AI carry out a sync without prior knowledge of the project.
- A sync must pass: build, architecture check, unit tests, and the verification registered for that upstream; upstreams involving the runtime core must also run the real-device checklist in the document (initializing a Termux environment, apt installs, starting a distribution, etc.).
- The problem of upstreams deleting old versions is handled by the sync process storing artifacts of pinned versions on this project's release page; the lock file records both the official URL and this project's archive URL, and builds prefer the archive.
- When adding an upstream, the registration file under `upstream/` must be added in the same commit, otherwise it is not merged.

## Rationale

- Sync is repetitive work with fixed steps and verifiable results, suitable for being written as a process handed to an AI, while people only review the result.
- Each upstream's special cases (for example, PRoot's dependency libraries need renaming, the Termux repository deletes old versions) are written in the registration file instead of passed on by word of mouth.
- After archiving to this project's release page, upstream deletions no longer break builds, and the corresponding source required by the GPL has a fixed place to be provided.

## Alternatives considered

- **Each upstream writes its own scripts and docs**: scattered entry points; newcomers do not know which upstreams exist or where to start.
- **Automated update tools such as Renovate and Dependabot**: they only cover standard dependencies like Maven and npm, not Termux packages, bootstrap packages, or rootfs images; they can be used for standard dependencies later and coexist with this process.
