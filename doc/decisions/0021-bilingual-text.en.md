[中文](0021-bilingual-text.md)

# 0021 Documents and other text come in at least Chinese and English

Status: Accepted

## Background

Interface copy has always been written in both Chinese and English (`values-zh` and `values`), but the documents in the repository (AGENTS, CONTRIBUTING, architecture, design, development guide, decision records) are Chinese only. Contributors who do not read Chinese cannot understand the project's rules and reasons, and the AI tools they use can only rely on ad-hoc translation, which is error-prone.

## Decision

- Text meant for people to read comes in at least Chinese and English: interface copy, documents, decision records, descriptions in upstream registration files, plugin manifests and plugin documents, PR and issue templates. Code comments and commit titles remain English only, as before.
- Documents: the Chinese file keeps its original path; the English version sits in the same directory with the same name plus a `.en.md` suffix (for example `doc/design.md` and `doc/design.en.md`, `AGENTS.md` and `AGENTS.en.md`). The first line of the two files links to each other.
- README keeps the current approach: one file with a Chinese section and an English section. GitHub's PR and issue templates cannot be split by language either, so both languages go in the same file.
- Text fields in JSON such as registration files and plugin manifests use objects containing both `en` and `zh`, consistent with the plugin manifest's text format.
- When changing content in one language, the other language must be changed in the same commit. When the two disagree, the intent of the commit that made the change prevails, and it is fixed within the same PR.
- CI check: every `.md` (except READMEs and templates under `.github`) has a counterpart in the other language; the build fails when one is missing and names the missing file.

## Rationale

- Chinese is the project's main discussion language; English lets more people and tools take part, and writing both means nobody relies on ad-hoc translation.
- Two separate files each read completely; putting them in the same directory with a suffix means the other one is found at a glance when editing one.
- Whether the content agrees cannot be checked automatically, but missing files can; CI at least guarantees that only one language is never written.

## Alternatives considered

- **Chinese and English interleaved in the same file**: long documents are hard to read, and changes easily end up half-translated.
- **English in a separate `doc/en/` directory**: links and directory structure need two sets of maintenance, and it is easy to forget the other place when editing Chinese.
- **Translate uniformly only at release time**: the English lags far behind in between, and contributors see outdated rules.
