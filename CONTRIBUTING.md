<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Contributing

This repository is a personal collection of apps, drivers, and integrations for the
[Hubitat Elevation](https://hubitat.com/) platform. This guide covers the conventions to
follow when contributing or adapting the code.

## Code conventions

[`ARCHITECTURE.md`](ARCHITECTURE.md) is the authoritative reference. Each rule there has an id and
a level (MUST, SHOULD, MAY); [`ARCHITECTURE_CHECKLIST.md`](ARCHITECTURE_CHECKLIST.md) lists them on
one page. A deliberate deviation is marked in the code with `// arch:ok <rule-id>: <reason>`. In brief:

- **Statically typed Groovy** — declare concrete types, avoid `def`; the more involved
  apps/drivers use `@CompileStatic` where the platform allows it.
- **A single version constant** per source file — `@Field static final String CODE_VERSION = "x.y.z"` for
  Groovy, `const CODE_VERSION = "x.y.z"` for companion HTML/JS — bumped once per release, the last
  digit unless the maintainer says otherwise.
- **One convergence point:** `installed()` and `updated()` both delegate to one method, so
  configuration and subscriptions are wired up in exactly one place: `initialize()` in apps and
  most drivers, `configure()` in a Zigbee or Z-Wave driver with no startup work.
- **Three-bool logging discipline** — `txtEnable` / `debugEnable` / `traceEnable` gate
  their respective log levels; debug/trace default off (or auto-off after a delay). Every file
  carries the full set of log helpers.
- **Every source file carries an `SPDX-License-Identifier` header** (see License below).

See [`ARCHITECTURE.md`](ARCHITECTURE.md) for the full set, including platform semantics
(event dedup, `state` vs `atomicState`, scheduling, async HTTP) and the sandbox rules.

## Repo layout

```
apps/             Automation and dashboard apps          (see apps/README.md)
drivers/          Zigbee / BLE / cloud device drivers    (see drivers/README.md)
integrations/     Parent-app + child-driver vendor integrations (see integrations/README.md)
scripts/          Off-hub scripts: browser userscripts, Google Apps Script, test helpers,
                  the shared-block sync tool and the docs evidence check
shared/           One source for helpers copied into apps and drivers (see shared/README.md)
docs/             Platform reference docs               (see docs/README.md)
tests/            Cross-project tests and their snapshots
ARCHITECTURE.md   Coding conventions & platform semantics (authoritative)
README.md         As per usual convention
TESTING.md        Testing methodology & the closed-loop contract
TEST_COVERAGE.md  Every app, driver and integration with its tests
TODO.md           Work that spans several apps; links to per-project backlogs
catalog.json      Projects past work-in-progress: a permanent id, a name and the files
```

## Marking work-in-progress

A directory containing an empty file named `.wip` is treated as **work-in-progress** and
intentionally hidden from ancestor/index narratives. The directory's own `README.md` is
still authoritative; only mentions from parent READMEs (e.g. the root `README.md`,
`integrations/README.md`) are suppressed until the marker is removed. Find all WIP
directories with `git ls-files | grep '\.wip$'`.

When the marker goes, add the project to [`catalog.json`](catalog.json): an id that will never
change, its name, its area and its files. A new app or driver that starts without a marker is added
in its first commit.

Work-in-progress code is held to every rule in `ARCHITECTURE.md` except `app-ui-version-lockstep`;
mark the exception with `// arch:ok app-ui-version-lockstep: work in progress`.

## Device spec files

A `*_specs.groovy` file next to a driver (e.g. `drivers/sinope/Sinope_switch_specs.groovy`) is reference material, not code: comments only, recording the device's Zigbee node descriptor and its cluster and attribute tables. Don't install it on a hub.

## Building a dashboard SPA — conventions

Some apps in this repo aren't automations — they're **dashboards**: a Groovy app that serves a single-page HTML app and backs it with `/api/*` JSON endpoints (e.g. [`apps/HubInspector/`](apps/HubInspector/), [`apps/MultiHubInventory/`](apps/MultiHubInventory/)). [`apps/HubInspector/hub_inspector_ui.html`](apps/HubInspector/hub_inspector_ui.html) is the reference implementation — match its conventions rather than inventing simpler ones (a leaner dashboard built without them tends to look done but be unusable).

**The served-HTML pattern**

- The HTML lives in the hub's File Manager; the Groovy serves it via `downloadHubFile()` from a `mappings` route (`path('/ui.html') { action: [GET: 'serveUI'] }`) behind an OAuth check.
- `serveUI()` substitutes `${access_token}` and `${api_base}` placeholders into the HTML so the page can call its own `/api/*` endpoints **same-origin** (browsers can't reach another hub directly — see [`ARCHITECTURE.md`](ARCHITECTURE.md) "Cross-origin (CORS)…").
- **Two-part deploy:** push the Groovy *and* upload the HTML to File Manager — pushing only the Groovy leaves the UI stale. Keep both files' `CODE_VERSION` constants in lockstep.
- Develop hub-free behind a `WORKBENCH = true` toggle + mock data, and unit-test the pure SPA helpers in Node (Mode 3 — see [`TESTING.md`](TESTING.md) §2.1).

**Display conventions (these are the difference between a demo and a usable tool)**

- **Device names are always links.** HubInspector's helper: `dlink(id,n) → <a href="/device/edit/{id}" target="_blank">{name}</a>`. A flagged device you can't click is a device you can't find. In a *multi-hub* SPA the link must point at the device's **own hub** (`{hubWebBase}/device/edit/{id}`), not the serving hub — so expose each hub's web base (scheme+host only, never the token) to the page.
- **Counts link too:** `dlistlink(count, ids) → /device/list?ids=...`.
- **Inactivity is absolute days since last activity, color-thresholded** — never a bare timestamp. Tiers mirror HubInspector: `< inactivityDays` (default 7) green (`--ok`); `≥ inactivityDays` orange (`--warn`); `≥ 2× inactivityDays` (14d) red (`--crit`); `"Never"` if no activity.
- **Classify devices properly.** The raw `controllerType` field (under `device` in `/device/fullJson`) is incomplete (null for LAN, cloud, and virtual devices; leaks codes like `HKC`). Reuse HubInspector's `classifyDevice` cascade (authoritative `isZigbee`/`isZwave`/… flags + a parent-app → integration lookup), not the raw field.
- **Reuse the UI primitives:** the sortable/filterable table helper (`tbl()`), the badge classes, and the card helpers — over one-off implementations.
- **Header links:** the SPA header should include a **⚙ Settings** link to the app's Hubitat config page (`/installedapp/configure/{id}`, derived from `api_base` by matching `^(https?://[^/]+)/apps/api/(\d+)`) and a **Docs ↗** link to the app's README on GitHub — matching HubInspector. Omit the Settings link when `api_base` is the literal placeholder (WORKBENCH mode — no match).

## Platform reference docs

`docs/hubitat-*.md`, indexed in [`docs/README.md`](docs/README.md), record what the hub does where Hubitat's documentation is silent or wrong. [`docs/EVIDENCE.md`](docs/EVIDENCE.md) says which file a fact belongs in and how to mark its evidence: every fact says whether it was probed on a hub (with the firmware), read from the hub's own code, stated by Hubitat staff or the docs, reported by another user, or inferred. `scripts/check-doc-evidence.py` checks the marks.

## Submitting changes

- New source files must carry an `SPDX-License-Identifier: MIT` header.
- A few files, most under `drivers/`, are derived from upstream community work and remain under
  **Apache-2.0** — preserve each such file's existing upstream attribution header; don't
  relicense it.
- Keep commits focused; let the diff and the docs explain the change rather than the
  commit body.

## Further reading

- [`ARCHITECTURE.md`](ARCHITECTURE.md) — coding conventions & platform semantics.
- [`TESTING.md`](TESTING.md) — testing methodology and the closed-loop test contract.
