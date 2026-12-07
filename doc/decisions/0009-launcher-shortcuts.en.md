[中文](0009-launcher-shortcuts.md)

# 0009 Long-press icon: four dynamic entries plus a fixed repair mode

Status: Accepted

## Background

Users often return from the home screen straight to what they were doing. When an environment or plugin problem makes the app fail to open, an entry that does not go through normal startup is also needed.

## Decision

Dynamic shortcuts: continue using an environment, new session in that environment, connect to the most recent SSH host ("Add SSH host" when there are no hosts), plugin marketplace; names update with state. Repair mode is a static shortcut; when opened it does not load plugins or run startup scripts, and it can reset environments that failed to start and disable all plugins.

## Rationale

A static shortcut does not depend on the app having run once before, so repair mode stays reachable when the app has problems. Launcher3 (Pixel and others) shows at most 4 items with static items first, so the plugin marketplace does not appear on those launchers; this is an accepted trade-off.

## Alternatives considered

Make repair mode a dynamic shortcut too; keep only three dynamic entries.
