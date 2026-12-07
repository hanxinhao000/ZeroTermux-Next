[中文](0012-language-switch.md)

# 0012 Switch language in-app without recreating pages

Status: Accepted

## Background

Since Android 13 the system supports "App languages", but switching recreates the Activity by default, losing page state and scroll position and flashing the screen.

## Decision

"Language" in Settings syncs with the system's app languages (since Android 13); the Activity declares that it handles language changes itself. When switching, the current screen is captured and covered on top, and fades out once the new language has finished drawing. Before Android 13 the app saves the choice itself and reopens pages.

## Rationale

Switching language does not lose the current page, and the transition is smooth.

## Alternatives considered

Follow the system and offer no in-app setting.
