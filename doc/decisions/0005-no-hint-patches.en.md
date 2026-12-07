[中文](0005-no-hint-patches.md)

# 0005 Do not patch design gaps with hint sentences

Status: Accepted

## Background

Interfaces often carry hints like "you can only delete environments you created" or "please select at least one item". They exist because the design allows operations that should never happen, and then uses words to remedy them.

## Decision

Operations that cannot be performed must not appear: for example, Native Termux does not enter multi-select; of the two switches under "environment page display", at least one stays on, and turning off the last one turns the other on automatically.

## Rationale

A first-time user can complete tasks without reading instructions, and the interface stays quieter.

## Alternatives considered

Keep the operation and show a hint or error when it is performed.
