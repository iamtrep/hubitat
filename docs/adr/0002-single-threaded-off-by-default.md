<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# 0002. `singleThreaded` off unless a named race needs it

## Status

Accepted, 2026-12-28.

## Context

`singleThreaded: true` makes every entry point of an app or driver instance take turns. It costs
nothing while executions do not overlap, and a lot when they do: a call that waits more than
120 s is dropped and never runs, about 40 waiting event handlers delay event delivery for every app
on the hub, a slow parent stalls every child that calls into it, and two flagged instances that
call each other can hang until the drop. Narrower fixes exist for most races: replacing whole
`state` keys, `atomicState` in a small app, `@Field static` concurrent structures, a queue drained
on one thread, or recomputing from the source. The flag had been added to many files without a
named race.

## Decision

The flag is off by default. It is turned on only when a race is named (the key, the entry points
that read, change and write it back, and what a lost write costs) and the narrower alternatives
do not fit. The reasoning is recorded in a comment at `definition()`. It is never set on an
instance whose handlers block, and on at most one side of a parent and child that call each other.

Rules: `single-threaded-by-evidence`, `name-the-race`, `single-threaded-no-blocking`,
`single-threaded-one-side`, `single-threaded-tolerate-drop`, `safety-not-behind-queue`
([Concurrency: when to use `singleThreaded`](../../ARCHITECTURE.md#concurrency-when-to-use-singlethreaded)).

## Consequences

- Each flagged file says why it is flagged, so the choice can be checked and undone.
- Unflagged code handles concurrency itself, with the narrowest pattern that fits.
- A flagged instance tolerates a dropped call; a safety action in it has a retry.
