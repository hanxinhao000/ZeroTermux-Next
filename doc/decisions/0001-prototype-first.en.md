[中文](0001-prototype-first.md)

# 0001 Finish the interface first; integrate the runtime core later

Status: Accepted

## Background

ZeroTermux's main problems are in the interface and interaction: features are scattered and first-time users cannot find their way in. The selection and interface of the runtime core (PRoot, Native Termux, AVF) are still under discussion.

## Decision

Build all pages and interactions completely first with Kotlin, Jetpack Compose, and Material 3, with environments, terminal, SSH, and sync replaced by a mock backend. The mock backend is separated from the interface through an interface (such as `EnvironmentBackend`); the real implementation will implement the same interface.

## Rationale

The interface can be reviewed and revised independently without being blocked by the progress of the runtime core; the interface is defined after the UI is complete, so it can be designed around actual needs.

## Alternatives considered

Integrate the runtime core first and fill in the interface later: this repeats ZeroTermux's problem of the interface accumulating on top of features.
