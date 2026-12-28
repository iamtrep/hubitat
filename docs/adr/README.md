<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Architecture decision records

An architecture decision record (ADR) states one decision that shapes the code in this repository,
why it was made and what follows from it. The rules themselves are in
[`ARCHITECTURE.md`](../../ARCHITECTURE.md); a record explains a rule that was contested,
reversed or costly, so the question is not reopened without new facts.

## Format

Each record follows Michael Nygard's form
([Documenting Architecture Decisions](https://cognitect.com/blog/2011/11/15/documenting-architecture-decisions)):

- **Title**: a short noun phrase, as the file's heading.
- **Status**: `Proposed`, `Accepted`, `Deprecated`, or `Superseded by` a later record.
- **Context**: the forces at play: platform facts, costs, what went wrong before.
- **Decision**: what is done, in full sentences.
- **Consequences**: what becomes easier or harder, the good and the bad.

A record names the rule ids it explains and links the guide section that holds them.

## Numbering and changes

Files are named `NNNN-short-title.md`, numbered in order of writing. A number is never reused.

A record is not edited after it is accepted, except to change its status. A changed decision gets
a new record; the old one stays, marked `Superseded by` the new one, and the new one names what it
supersedes.

## Records

| # | Decision | Status |
|---|---|---|
| [0001](0001-one-file-per-app-or-driver.md) | One file per app or driver; no Hubitat libraries; shared blocks copied in | Accepted |
| [0002](0002-single-threaded-off-by-default.md) | `singleThreaded` off unless a named race needs it | Accepted |
| [0003](0003-secrets-encrypted-by-default.md) | Secrets encrypted at rest by default, with an opt-out | Accepted |
| [0004](0004-rule-levels-and-exceptions.md) | Rule levels set how a deviation is graded; exceptions are marked in the code | Accepted |
