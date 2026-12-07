[中文](0008-permissions.md)

# 0008 Permissions grouped like the original ZeroTermux; home reminds only of basic permissions

Status: Accepted

## Background

Running environments in the background needs permissions such as notifications and battery-optimization exemption; the original ZeroTermux also needs permissions for floating windows, installing apps, and more. Asking for all of them at once scares first-time users; never reminding means sessions get killed by the system.

## Decision

"Permissions" in Settings has two groups: Background (notifications, unrestricted battery use, display over other apps, phone maker background rules) and Files and installs (all files access, install unknown apps). Only when notifications, battery optimization, or all-files access is missing does the home page remind above "Continue", with "Don't remind me" and "Open settings" to choose from. Feature permissions such as camera, contacts, and SMS are left for the plugins that need them to request.

## Rationale

Reminders target only the permissions that affect basic use; other permissions are requested when needed.

## Alternatives considered

Request all permissions one by one at first launch.
