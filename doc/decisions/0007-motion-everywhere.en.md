[中文](0007-motion-everywhere.md)

# 0007 Every state change has a transition

Status: Accepted

## Background

When only some places have animation, the places without it look abrupt: buttons suddenly swap, lists suddenly jump, titles suddenly change.

## Decision

Entering a page pushes in from the left and going back reverses; bottom bar switches cross-fade; list insertions and removals shift smoothly; buttons, states, switches, and titles fade in and out in place; the theme and light/dark colors all transition together. Pages take about 300 ms, local changes about 150 ms, following the system "remove animations" setting.

## Rationale

Consistent transitions let people see what changed in the interface.

## Alternatives considered

Add animation only to page switches.
