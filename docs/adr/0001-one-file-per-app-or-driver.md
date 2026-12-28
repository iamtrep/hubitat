<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# 0001. One file per app or driver

## Status

Accepted, 2026-12-28.

## Context

Many apps and drivers need the same helpers: logging, the version check, secret storage, OAuth
setup. Hubitat libraries (`#include`) would let them share one copy on the hub. A library gives
no architectural separation, though: its code shares the including file's namespace, lifecycle and
sandbox, so it is an include file, not a module. It also adds a second piece of code, the
library, that has to be on every hub at a version that matches each file including it.

## Decision

No Hubitat libraries. Every app and driver goes to the hub as one file. A helper that several
files need lives once in `shared/<block>.groovy` and is copied into each file that uses it;
`shared/manifest.json` lists which files take which block, and `scripts/shared_sync.groovy`
keeps the copies identical to the source. A shared function is edited in `shared/`, never in a
copy.

Rules: `no-hub-libraries`, `shared-blocks-in-step`, `use-shared-blocks`
([Hubitat libraries are not real modularity](../../ARCHITECTURE.md#hubitat-libraries-are-not-real-modularity),
[Shared helpers: copied in, kept in step](../../ARCHITECTURE.md#shared-helpers-copied-in-kept-in-step);
the blocks are listed in [`shared/README.md`](../../shared/README.md)).

## Consequences

- Each app or driver installs alone, by its import URL or a package manager, with nothing else to
  install first.
- The same code appears in many files; a fix to a block changes, and commits, every file that takes it.
- The sync tool's `--check` finds a copy that drifts from its source; a helper that duplicates a
  block under a new name is left to review.
