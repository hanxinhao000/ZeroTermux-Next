[中文](0015-ai-operates-terminal.md)

# 0015 AI keeps operating the terminal; settings decide which commands need confirmation

Status: Accepted, supersedes [0014](0014-ai-commands-not-run.en.md)

## Background

0014 only let the AI fill one command into the command line. Real tasks usually take several steps: check first, then install, then verify the result, and each step depends on the previous step's output. Copying, pressing Enter, and asking again step by step wastes most of what the AI offers.

## Decision

- The AI keeps operating in the current session: at each step it is asked what to do next, the command is typed and executed, the output is read, and it is asked again, until the AI reports the task done or a person presses stop.
- While running, the bar above the input area shows the current step and "Stop"; after stopping, the terminal is handed back to the person immediately. Commands run by the AI are marked with ✦ in the terminal. During AI operation, the person's keyboard input pauses to avoid interleaving with the AI's commands.
- "Confirmation before running" in Settings has three levels, defaulting to the first:
  - read-only commands run directly; the rest ask first (install, delete, write files, `sudo`, and other system-changing commands stop first);
  - every command asks first;
  - everything runs directly.
- Read-only is judged locally from the command text; neither the AI's markers nor symlink resolution are used: expansion results and link targets invisible to the command line are all treated as risky. A command line containing a pipe, redirection, command substitution, `;`, `&`, a newline, a `VAR=` prefix, or a command name containing `/` counts as modifying; only `git status`/`log`/`diff`/`show` without `--output`, `command -v`, `find` without write, execute, or print actions, `tail` without following output, `file` without compiling magic files, `date`/`hostname` without arguments, and known tools with only `--version`/`--help`, plus the listed read-only tools, count as read-only.
- File-reading tools (cat, head, tail, grep, wc, file, stat, find, ls, du) additionally require: no recursive option (grep's `-r`, `-R`, `--recursive`, `--directories=recurse`, `-d recurse`; ls's `-R`), no `*`, `?`, `[` wildcards in arguments, and no absolute paths, paths starting with `~`, or paths containing `..` segments.
- Sensitive reads always ask first: when any argument of a command contains `.ssh`, `.gnupg`, `.env` (including files starting with `.env.`), `.netrc`, `.npmrc`, `.pypirc`, `.git-credentials`, `.aws`, `.kube`, `.docker`, `shadow`, `id_rsa`, `id_ed25519`, `id_ecdsa`, or a file ending in `.pem`, `.key`, `.p12`, `.pfx`, even a read-only command waits for confirmation; commands that read environment variables such as `printenv` are not read-only.
- Output of commands run by the AI is always sent to the AI: the loop itself needs it to decide the next step.
- When confirmation is needed, the bar shows the command and its purpose, with options to run, skip, or stop.
- Connection methods still support only the OpenAI and Anthropic formats, and the assistant is off by default.
- After turning off the AI assistant, no AI marks appear in the terminal and ongoing tasks stop immediately; the settings home keeps this row for turning it back on.

## Rationale

- Multi-step tasks are completed continuously by the AI while people intervene only where there is risk; this saves far more effort than copying commands one by one.
- By default only read-only commands pass, limiting the cost of mistakes to "the person taps run"; those willing to let go can switch to running everything.
- Command output always goes to the model provider: reading keys, tokens, or environment variables hands them over, so sensitive reads need human confirmation just like modifications.
- The stop button is always visible, and commands and output stay in the terminal, so people always know what the AI did.

## Alternatives considered

- Only fill in commands without executing (0014): too tedious for multi-step tasks.
- Always execute everything: the risk falls on each individual, unsuitable as a default.
- Open a new session for the AI: does not disturb the current session, but tasks usually need to continue in the current directory and environment, so users chose to operate in the current session.
- Use the read-only marker given by the AI: a wrong model label would bypass confirmation, so commands are judged locally.
