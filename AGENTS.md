<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Guide for coding agents

Apps, drivers and integrations for the Hubitat Elevation hub, in Groovy. This file says what to
read and check; the rules are in the documents it links, and those win if this file disagrees.
`CLAUDE.md` is a symlink to it.

## Read first

| Before you | Read |
|---|---|
| Change any code | [`ARCHITECTURE_CHECKLIST.md`](ARCHITECTURE_CHECKLIST.md) (every rule, one line each), the sections of [`ARCHITECTURE.md`](ARCHITECTURE.md) your change touches, and the project's own `README.md` and `ARCHITECTURE.md` where it has them |
| Add or change a test | [`TESTING.md`](TESTING.md); the file's row in [`TEST_COVERAGE.md`](TEST_COVERAGE.md) changes in the same commit |
| Write a helper function | [`shared/README.md`](shared/README.md): it may exist already |
| Build a dashboard page | [`CONTRIBUTING.md`](CONTRIBUTING.md), "Building a dashboard SPA" |
| Rely on what the hub does | [`docs/README.md`](docs/README.md), the index of platform facts |
| Add a platform fact | [`docs/EVIDENCE.md`](docs/EVIDENCE.md) |

## Easy to get wrong

- **Shared functions are copies.** Edit the block in `shared/`, never the copy in an app or driver,
  then run the sync command below.
- **`ARCHITECTURE_CHECKLIST.md` is generated.** Edit `ARCHITECTURE.md` and regenerate it.
- **A deliberate deviation from a rule is marked** in the code: `// arch:ok <rule-id>: <reason>`.
- **Upstream license headers stay.** Some files are Apache-2.0 or GPL-3.0; the
  [`README.md`](README.md) lists them.

## What you cannot check, say

The hub runs this code in a sandbox: code that compiles on a computer can still fail there. When an
answer needs a hub or a physical device, say that it is untested and what test would settle it.
Don't present a guess about the platform as a fact, and don't record one in `docs/` with a stronger
evidence mark than it has.

Don't push code to a hub, change its settings or send commands to its devices unless the user asks:
hubs run real homes. Never put hub addresses, access tokens, device ids or logs from a real hub in a
file or a commit message.

## Checks

From the repository root:

```
groovy scripts/shared_sync.groovy --check --all    # shared copies match their source
groovy scripts/shared_sync.groovy sync <file>      # update the copies in a file
python3 scripts/check-arch-rules.py                # rule lines and the generated checklist
python3 scripts/check-arch-rules.py --write        # regenerate the checklist
python3 scripts/check-doc-evidence.py              # evidence marks in docs/
```

Tests are in the `tests/` folder beside the code. The `.js` tests and the Groovy extraction tests run
without a hub; a script marked `TEST-LIVE` in its header needs one.

Commits and licensing: [`CONTRIBUTING.md`](CONTRIBUTING.md), "Submitting changes".
