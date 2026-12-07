[中文](0006-chinese-line-breaking.md)

# 0006 Chinese breaks lines by word; info items move as a whole

Status: Accepted

## Background

Android breaks Chinese text character by character, often splitting words like "distribution" and "battery optimization" across two lines, and information joined with " · " can also break in the middle.

## Decision

All interface text goes through `stringResource` and `pluralStringResource` in `common/TextWrapping.kt`: ICU tokenization inserts unbreakable joiners inside words, and a word list supplements product terms the general dictionary segments incorrectly. Multiple pieces of information are joined with `facts()`, each item never breaking internally; names embedded in sentences are wrapped with `keepTogether()`.

## Rationale

When text does not fit, the whole item moves to the next line, so reading is not interrupted; tokenization results are cached, so there is no extra cost while scrolling.

## Alternatives considered

Manually adjusting copy length at each place; relying on the system's line breaking.
