[中文](0014-ai-commands-not-run.md)

# 0014 AI assistant fills commands into the command line without running them

Status: Superseded by [0015](0015-ai-operates-terminal.en.md)

## Background

The AI assistant in the terminal generates commands from a text description. A generated command may not match the intent, or may delete files or change the system; commands executed in the terminal cannot be undone.

## Decision

- Commands produced by the assistant are only filled into the terminal's input line, with a sentence explaining what they do. A person reviews them and presses Enter to run, or edits them first.
- Connection methods support only two general formats: OpenAI (Chat Completions) and Anthropic (Messages API). The former covers most providers and local model services; the latter is also used by other services. Options are named after the format's origin, and the services each suits are written in the description below the option.
- The assistant is off by default; only after it is enabled in Settings and a connection is configured does the AI button appear in the terminal.

## Rationale

- The cost of one more look before executing is low, while the cost of a mistaken execution can be high.
- The two formats cover the vast majority of services; there is no need for a separate setting per provider.
- Off by default: people who do not need AI never see it, and terminal content is never sent to a third party.

## Alternatives considered

- Execute directly after generating: one step faster, but cannot prevent mistaken execution.
- Provide presets for each provider: many settings, high maintenance cost, and most services are already compatible with one of the two formats above.
