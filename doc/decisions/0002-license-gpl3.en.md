[中文](0002-license-gpl3.md)

# 0002 Release under GPL-3.0

Status: Accepted

## Background

Both Termux and ZeroTermux are released under GPL-3.0. The project will need to reuse their code later, for example the terminal view and package-management-related parts.

## Decision

The whole repository is released under GPL-3.0, and contributions are accepted under the same license.

## Rationale

Only by staying consistent with upstream can its code be reused directly.

## Alternatives considered

Apache-2.0 or MIT: more permissive, but cannot be merged with GPL code.
