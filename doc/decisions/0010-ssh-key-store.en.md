[中文](0010-ssh-key-store.md)

# 0010 SSH authentication picks from centrally managed keys

Status: Accepted

## Background

The prototype originally let each SSH host pick a "sample identity" separately. In real use the same key serves multiple hosts and SFTP sync, and the public key needs to be viewable and copyable.

## Decision

"SSH keys" in Settings centrally manages keys and security keys: generate, import from a file, register a security key, view public keys and fingerprints, and see which hosts use them. SSH hosts and SFTP sync pick from here, and the selection menu can also generate or import one on the spot. After a key is deleted, the hosts and sync that used it must choose an authentication method again.

## Rationale

Keys are maintained in one place, and the impact of changing or deleting one is visible.

## Alternatives considered

Each host keeps its own keys.
