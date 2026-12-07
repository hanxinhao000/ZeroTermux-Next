[中文](0004-attention-states-only.md)

# 0004 Show only states that need attention

Status: Accepted

## Background

Environment rows originally wrote a state for every environment, including "stopped" and "available". Most environments are idle most of the time, and a screen full of state words makes the real problems less visible.

## Decision

Only running (green), starting (yellow, spinner), and could not start (red) show a dot and a state word. Idle environments show no state; the button at the end of the row (Start, Open terminal, Continue, Retry) explains what can be done.

## Rationale

State information appears only when it needs handling, and the row-end button already expresses the idle state.

## Alternatives considered

Show a state word for every environment.
