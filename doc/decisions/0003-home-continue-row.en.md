[中文](0003-home-continue-row.md)

# 0003 Home uses a single "Continue" row; launch does not go straight to the terminal

Status: Accepted

## Background

Many similar apps open straight into the terminal, or put a large "continue your last work" card on the home page. The former forces users to leave the terminal before managing or switching environments; the latter takes up most of the home page while most of its content goes unused.

## Decision

Returning from the background keeps the page left open. After a normal exit, reopening enters the default start page; the top of the home page has only a single "Continue <environment> · <time>" row, which returns to the most recent session when tapped and is not shown when there is no session.

## Rationale

One row is enough to get back to work without crowding out the environment list; people returning from the background expect to see the page they left anyway.

## Alternatives considered

Launch straight into the terminal; a large "continue your last work" card.
