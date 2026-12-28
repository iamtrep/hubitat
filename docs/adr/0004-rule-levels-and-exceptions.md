<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# 0004. Rule levels set how a deviation is graded; exceptions are marked in the code

## Status

Accepted, 2026-12-28.

## Context

The guide stated its rules in prose, cited by heading, applied to new and touched code alike.
Nothing said which rules protect data, events or safety and which are preferences, a deliberate
deviation left no record, and each review repeated the same judgement on the same lines.

## Decision

Every rule ends with a line giving a fixed id, a level, what it applies to (apps, drivers) and how
it is checked (`lint`, `test`, `review`). The levels carry the meanings of
[RFC 2119](https://www.rfc-editor.org/rfc/rfc2119.txt): MUST is an absolute requirement, SHOULD
holds unless a written reason says otherwise, MAY is a pattern on offer. An id is never reused or
renamed.

A change is reviewed before it is pushed, on the code it touches; a review of all code runs on
request. In both, a MUST deviation is an error and a SHOULD deviation a warning; a MAY rule is never
a finding. A deliberate deviation carries `// arch:ok <rule-id>: <reason>` on the line, the line
above, or once at `definition()`.

Example: `must-run-misfire` · MUST · apps, drivers · review. See
[Reading the rules](../../ARCHITECTURE.md#reading-the-rules) and [the checklist](../../ARCHITECTURE_CHECKLIST.md).

## Consequences

- `scripts/check-arch-rules.py` generates the checklist and fails on a malformed rule line, a
  duplicate id, or a marker without a reason or with an unknown id.
- A marked deviation is settled once; later reviews list it with its reason.
- Existing code meets the rules when next changed or when a full review finds it; no sweep.
