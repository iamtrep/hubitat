<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hub Inspector Architecture Guide

This document is the contributor-facing architecture guide for Hub Inspector.

Use it to make feature additions that reinforce the current design instead of eroding it. It is intentionally prescriptive. `README.md` explains what the app does. `CODE_REVIEW.md` records review findings and accepted tradeoffs. This file defines how future changes should be built.

> **Read first:** [`/ARCHITECTURE.md`](../../ARCHITECTURE.md) — repo-wide Hubitat development principles and platform constraints (sandbox restrictions, `state` semantics, async-call ceiling, static typing, date handling, generic API endpoint design, app/UI version sync, fail-soft defaults). This guide assumes that document and adds Hub Inspector specifics on top.

## Purpose

Hub Inspector is a Hubitat app plus a single-file SPA:

- `HubInspector.groovy` owns hub data collection, API shaping, scheduling, caching, enrichment, and lifecycle behavior.
- `hub_inspector_ui.html` owns rendering and interaction, but should stay thin and consume server-shaped data rather than inventing its own data model.

The architecture is optimized for:

- graceful degradation when hub endpoints fail or time out
- low repeated load on the hub during dashboard and health refreshes
- server-side normalization of irregular Hubitat payloads
- a small set of reusable UI primitives instead of ad hoc rendering paths

## Guiding Principle: The Hub Is The Constrained Side

The hub is a small 4-core ARM board sharing memory with every other Hubitat app on the device. The browser is, in practice, an order of magnitude faster with effectively unbounded RAM relative to this workload. Optimize accordingly.

- Ship slightly larger normalized payloads to the browser rather than do CPU-intensive transformation on the hub.
- *Aggregation* means coalescing duplicate fetches and providing fail-soft semantics — not computing derived data the browser can compute trivially.
- *Normalization* means stable field names, payload shape, and date-to-epoch conversion — not sorting, ranking, diffing, threshold-evaluating, or HTML-cleaning.
- Sorts, top-N selection, set differences, snapshot diffs, threshold-based severity, HTML stripping, and percentage rollups all belong in the SPA.

When in doubt, ship raw and let the SPA derive. Examples in place: the Network tab's Zigbee LQI rollup and stale-neighbor flag (`zbMeshDetails()`), the Z-Wave mesh rollups and S0 flag (`zwMeshStats()`), app-label HTML cleanup (`noTags()`), and audit dates, which ship as epoch ms (`lastActivityTimeMs`, `createTimeMs`, `updateTimeMs`). The mesh rollups keep the values an older payload already carries.

## Scope: Troubleshooting, Not Monitoring

Hub Inspector exists to answer "what is wrong, and why?" when someone opens it. Some evidence has to be gathered before that moment, because a fault is often only visible against an earlier state: scheduled config snapshots, perf checkpoints and the 5-minute temperature samples run in the background for that reason. They record; they do not judge.

- **Background jobs collect and store, nothing more.** They never evaluate thresholds, and the app emits no events, notifications or device state: no child devices, no `sendEvent`/`sendLocationEvent`, no notification-device inputs.
- **Severity lives in the SPA**, computed against the configured thresholds (`TH` in `hub_inspector_ui.html`) only while a page is open. The thresholds are rough guides that draw attention to off-normal values, not calibrated limits, and nothing outside the UI should depend on them.
- **Alerting on hub metrics belongs to drivers and rules.** A hub-information driver that exposes memory, CPU load and temperature as attributes lets a rule fire at thresholds the user picks.

Test for a new feature: if it helps someone diagnose a problem while looking at the app, or preserves evidence they will need then, it fits. If it has to act when nobody is looking, it does not.

## System Shape

### Backend layout

`HubInspector.groovy` is divided into banner-marked sections (`// ===== NAME =====`). In file order: constants and caches; API mappings; page methods; API endpoint methods; data gatherers (aggregation); data collection (the request wrappers) followed by the feature-specific fetch helpers; analysis modules and protocol detection; the checkpoint, snapshot, file and audit systems; lifecycle. New code goes in the section that matches its job. Keep fetching, aggregation, analysis and endpoint code in their own sections.

### Frontend model

The UI is a vanilla JS SPA with one renderer per tab or feature area. It relies on reusable helpers, especially:

- `mc()` for metric cards
- `ni()` for name/value grid items
- `tbl()` for sortable, filterable, collapsible tables

The UI should render API data, not become a second backend.

## Caching Strategy

Caching is how the app honours the guiding principle: every avoided hub fetch is CPU and HTTP-pool headroom returned to the rest of the platform. Data is cached at three tiers, each with a different lifetime and failure mode. The tier and TTL for a given piece of data are deliberate design decisions, not free tuning knobs — changing one has architectural consequences.

### Tier 1 — Browser (SPA) cache

`hub_inspector_ui.html` wraps every aggregator fetch in `api(ep)`, backed by an in-memory `cache={}` object with a single flat TTL:

- `CACHE_TTL_MS = 120000` (2 min) applies uniformly to all cached endpoints.
- Two endpoints deliberately bypass it:
  - `snapshot/view` — a view must never serve a snapshot deleted since the list was cached. Snapshots and checkpoints are addressed by their `timestampMs` key, never by list position: both lists are prepended to.
  - `/api/live` — fetched via a raw `fetch()` in `refreshLive()`, never through `api()`, so the resource tiles' freshness is governed by the **server-side** TTLs below, not this cache. It runs only when the user presses a tile's Refresh button.
- Invalidation is mutation-driven, never time-pressured: the code that calls a mutating `post()` must `drop(ep)` every key the mutation affects (`post()` itself drops nothing), and `refreshPage()` drops the current tab's keys before re-rendering.

Consequence to keep in mind: for every tab except Live, the 2-minute SPA cache is the outer gate. The server TTLs only take effect on an SPA cache miss — first load, after a `drop`, after 2 minutes, or an explicit Refresh.

The page never polls the hub on its own: Hub Inspector is a troubleshooting tool, not a monitor. The only repeating timers are ones the user starts (audit progress, Matter log capture).

### Tier 2 — Server in-memory cache (`TTL_CACHE`)

Cached values live in one `@Field static final ConcurrentHashMap TTL_CACHE`, as `{data, at}` slots read through `cachedFetch(key, ttl) { … }` (fetch on a miss) and `cachePeek(key, ttl)` (read only), with the check `now() - at < ttl`. Like every `@Field static`, the map is **wiped on hub reboot, app reload and code push**, and `updated()` also clears it. Use this tier only for data that is safe to lose on a push.

TTLs are proportional to how fast the underlying metric actually moves, sized so repeated presses of the resource tiles' Refresh button (each `apiLive()` call fans out to five hub calls) do not hammer slow-changing endpoints:

| Constant | TTL | Cached data | Why this TTL |
|---|---|---|---|
| `SYSTEM_RESOURCES_CACHE_TTL_MS` | 10 s | free mem, CPU load, JVM memory | Fastest-moving; short TTL still coalesces a request's duplicate reads. |
| `RADIO_CACHE_TTL_MS` | 60 s | Z-Wave + Zigbee details (`/hub/zwaveDetails`, `/hub/zigbeeDetails`) | Slow fetches (the checkpoint and alert paths use an 8 s timeout and do not retry); 60 s avoids paying them per tab load. `/hub/zwaveTopology` is not cached. |
| `TEMPERATURE_CACHE_TTL_MS` | 60 s | hub temperature | Slow-changing. |
| `DATABASE_SIZE_CACHE_TTL_MS` | 60 s | database size | Grows over hours, not seconds. |
| `HUB_LIST_CACHE_TTL_MS` | 2 min | apps list (every path, via `fetchAppsList()`); devices list and device types for the Devices tab, snapshots and Performance (`fetchDevicesList()`, `buildCommunityDriverSet()`) | Large payloads; topology only changes on install/remove. One dashboard load or snapshot reads the apps list once. A fresh read refreshes the shared slot. The audit's finalize phase passes its own fresh devices list. |
| `DASHBOARD_DEVICES_MAX_AGE_MS` | 5 min | devices list and device types, Dashboard path only | The devices list is the dashboard's slowest read, and a tab returning after the SPA's 2-minute cache would always miss a 2-minute slot. Device counts tolerate a few minutes. |
| `RUNTIME_STATS_CACHE_TTL_MS` | 30 s | `/logs/json` runtime stats, read through `fetchRuntimeStats()` by the Network, Apps (`analyzeApps`) and Performance builds | The slowest read the app makes, and Network uses it only for `uptime`. Checkpoints (`doCreateCheckpoint`) and Compare -> Now pass `fresh = true`, which reads live and refreshes the slot; the async checkpoint chain keeps its own 60 s request. A failed read is not cached. |
| `HUB_DATA_CACHE_TTL_MS` | 30 s | `/hub2/hubData`: hub alerts, model, cloud-controller flag | Slow to build and read by several endpoints; 30 s folds one page load's reads into one fetch while alerts stay current. A failed read is remembered for 30 s (key `hubDataFailed`), so the other readers in the same load don't each wait out the timeout on a busy hub; `/hub/messages` does the same (key `hubMessagesFailed`, not cached on success). |
| `CPU_INFO_CACHE_TTL_MS` | 60 s | `/hub/cpuInfo`: core count, and the 1-minute load average parsed from the same response | Core count is constant per install; the 1-minute load average sets the TTL. |
| `LOAD_THRESHOLD_CACHE_TTL_MS` | 5 min | platform load threshold | Rarely changes. |
| `LOAD_THRESHOLD_CACHE_TTL_MS` (key `reliability`) | 5 min | `/hub/reliability/checkins` (Troubleshooting Center findings, Health payload only; firmware 2.5.3.104+) | Every read runs a hub scan of 0.5-1 s, so the slot bounds it to one scan per 5 min however many tabs, reports or exports ask. A failed read is cached as `[unavailable: true]`, the one slot that caches a miss: an uncached failure logs an error on every Health load. |
| `NETWORK_CONFIG_CACHE_TTL_MS` | 5 min | `/hub2/networkConfiguration` as read by `getAlertSignals()` (Ethernet + Wi-Fi, scheduled Bonjour restarts) | Changes only when the user edits Network Setup. The Network tab reads it uncached and refreshes the slot. |
| `INTEGRATION_OVERRIDES_CACHE_TTL_MS` | 5 min | File Manager overrides config | Picks up a re-uploaded config without a full Done; `updated()`/`apiClearCache()` reset it immediately. |
| `FW_UPDATE_CACHE_TTL_MS` | 1 hr | firmware-update check, Diagnostic Tool version list | Slow-moving; no value polling more often. A failed tool read is cached as empty, and a failed firmware check is remembered for 5 min (key `fwUpdateFailed`), so a down tool or endpoint costs no timeout per load; `apiFirmwareRefresh()` drops the list after a platform download. |
| *(none)* | process life | `@Field static volatile` fields `uiVersionCache`, `zwaveStackCache`, `hubModelCache` | Install-constant. `uiVersionCache` is refreshed on UI sync, `zwaveStackCache` is reset by `updated()`, and all three are re-derived after a code push. |

### Tier 3 — Persistent cache (`state` / File Manager)

Data that must **survive a code push or reboot** is stored in `state` or File Manager, never in a `@Field static`:

- `state.lastGithubVersion` / `state.lastGithubVersionCheck` — 1 hr refresh interval, **stale-while-revalidate**: `checkGithubVersion()` returns the last-known value immediately and fires an async refresh only if the value is older than 1 hr and none is pending (`githubVersionRefreshStartedMs` prevents a stampede, and counts as pending only for twice the request timeout, so a lost callback can't stop the checks). Persisted so the update badge never flickers to "Unknown" after a restart.
- `state.controllerTypeCache` — device enrichment (parent app type, controller type) keyed by device ID, with **no TTL** and no per-entry expiry (`enrichDevices()` only ever adds entries). Concurrent passes merge into the `@Field static` `CONTROLLER_TYPE_CACHE` working copy (loaded from `state` on first use) and persist a whole-value snapshot of it, so one pass can't drop another's entries. A device's parent and controller type are stable for its lifetime, and each entry costs a per-device `fullJson` fetch (against the 8-call cap), so the cache persists across reboots and is evicted *wholesale*, not by age, at exactly two points, both through `clearControllerTypeCache()`: `updated()` (any Done / settings save) and the manual "Clear Enrichment Cache" config button (`apiClearCache()`). An entry without `ctSrc: "device"` predates reading `controllerType` from `fullJson.device` and is re-fetched on sight, since a code push doesn't run `updated()`. This is the one cache where staleness is a *correctness* risk: if a device is re-parented, its entry stays wrong until the next Done or a manual clear.
- `cachedCheckpointIndex` — an in-memory mirror of the File-Manager-persisted checkpoint index. The file is the source of truth; the `@Field` copy is a read-through, refreshed on write and handed out as a defensive `ArrayList` copy so callers cannot mutate the shared cache.
- `state.zigbeeScanCache` — refreshed only on an explicit user scan (the scan perturbs Zigbee joins, so it is never auto-triggered); `fetchCachedZigbeeScan()` reads it without ever scanning.
- `state.cachedZwaveSignals` — fallback so ghost-node signals still render when the Z-Wave details fetch fails; rewritten on each Dashboard or Health load that fetches them.

### Memory the app holds

Everything kept in `@Field static` fields is bounded. The largest steady holder is `TEMP_SAMPLES`, capped at 8,640 five-minute samples (30 days): the same structure at 10× that size held about 4.9 MiB of heap, so the cap costs about 0.5 MiB. The audit result, the API timings (20 per endpoint) and the TTL slots are replaced, not appended. The device enrichment cache keeps one entry per device ever enriched, deleted devices included, until the next `updated()`. Audits, checkpoints and snapshots allocate much more while they run and release it when done. `uninstalled()` removes the instance's entries from the maps keyed by `app.id`.

### Request-scoped shared cache

`buildSharedCache()` is an orthogonal mechanism: a per-request map (no TTL) that coalesces duplicate fetches *within a single endpoint call*. It is the dedup layer; the TTL caches above are the cross-request layer. See *Required Patterns §2*.

### Rules for adding or changing a cache

- **Pick the tier by lifetime requirement.** Loss-on-push acceptable → Tier 2 `@Field static`. Must survive a code push → Tier 3 `state`/File Manager. Needed only within one request → the request-scoped shared map, not a new field.
- **Every cross-request cache needs an explicit TTL or an explicit invalidation path.** A cache that grows without expiration or invalidation is a regression. The only no-TTL exceptions are justified above: `controllerTypeCache` is evicted on `updated()`/manually, and the install-constant `@Field` fields (`uiVersionCache`, `zwaveStackCache`, `hubModelCache`) are wiped by a code push.
- **Set the TTL by volatility, not convenience** — reuse an existing tier (10 s / 60 s / 2 min / 5 min / 1 hr) rather than inventing a new value, and declare the constant beside the others near the top of the file.
- **Wire invalidation end to end.** A server-side mutation that changes cached data must drop both the server cache (or rely on its TTL) and the matching SPA key via `drop()`.

## API Endpoint Boundaries

The repo-wide guide defines the three endpoint categories — *app-owned*, *aggregator*, and *pure passthrough* — and the rule that pure-passthrough routes should not exist. The notes below are Hub Inspector specifics on top of that rule.

The Groovy app acts as an application server for the SPA, providing four things the browser cannot get from raw hub endpoints:

1. **Auth stability** via OAuth app endpoints, so the SPA does not require an active Hubitat admin session.
2. **App-owned persistence** — snapshots, checkpoints, generated reports, scan caches, settings.
3. **Aggregation** — collapsing multiple hub requests into a single response with shared-cache and fail-soft semantics centralized. Aggregation is about *coalescing fetches*, not about computing derived values; if the only thing the SPA cannot do directly is sort, slice, or threshold-check the result, that does not belong on the hub.
4. **Normalization** — stable field names, payload shape, date-to-epoch conversion, firmware/version compatibility.

Most Hub Inspector routes are app-owned. The aggregators are `/api/dashboard`, `/api/devices`, `/api/apps`, `/api/network`, `/api/health`, `/api/health/history`, `/api/live` and `/api/code`; they are justified by shared-cache, fail-soft behavior, and normalization the SPA should not duplicate.

The `mappings { }` block in `HubInspector.groovy` is grouped by category. Place new routes in the matching section.

## Contributor Prerequisites

Read this section — and the platform constraints in the repo-wide guide — before writing any code. These are not style preferences; they are facts that will cause silent failures or lost work if ignored.

### Test script structure

`tests/test-hub-inspector-api.sh` is a bash script that embeds a Python 3 program as a heredoc. The test logic is entirely Python; bash handles argument parsing and invocation. When adding new test coverage, write Python that matches the existing pattern — `ok()`, `fail()`, `warn()`, `section()`, `api_get()`, etc. Do not add pure bash test assertions.

### UI file deployment

The SPA (`hub_inspector_ui.html`) is deployed to the hub's File Manager. Editing the local file has no effect on the running app until it is uploaded. Upload changes through the hub's File Manager (Settings › File Manager) or its upload endpoint. The Groovy app's `/ui.html` endpoint reads the uploaded file from File Manager, injects runtime values like the access token and API base, and serves the resulting HTML directly.

## Required Patterns

The repo-wide guide already covers backend-owns-normalization, date handling, state/cache invalidation, and app/UI version sync. The patterns below are Hub Inspector specifics.

### 1. All hub HTTP calls go through the request wrappers

Do not add raw `httpGet` calls inside feature code when an existing wrapper pattern already covers the use case.

Use:

- `hubMapRequest()` for JSON responses that should behave like maps
- `hubRequest()` for text responses or non-map JSON payloads
- `hubRequestInternal()` only as shared infrastructure, not as a normal call site for new feature code
- `reqData()` as a short form of `hubMapRequest()` that returns the data or `null`

The wrappers retry once after a refused connection (`ConnectException`), never after a timeout: a hub that used the whole timeout is busy, and asking again doubles the wait and adds load.

**Array vs map responses:** `hubMapRequest()` always casts its result to `Map`. If an endpoint returns a JSON array, this silently produces an empty map or throws at the call site. Use `hubRequest()` for any endpoint that returns an array, then check `instanceof List` before casting:

```groovy
Object raw = hubRequest(MY_PATH, "my data", "json", 10)
if (!(raw instanceof List)) return []
List items = (List) raw
```

New fetch helpers must follow the repo-wide fail-soft defaults — map-shaped failures degrade to `null`/`{}`, list-shaped failures degrade to `[]`, text-fetch failures degrade to `null` — so the UI degrades partially instead of the endpoint collapsing.

### 2. Request-scoped shared data must stay shared

When one request path needs the same expensive data more than once, fetch it once and pass it down through a shared map.

Current examples include:

- `hubData`
- system resources
- temperature
- database size
- hub alerts

If a new Dashboard, Health, or Network feature needs data that is already naturally request-scoped, extend the shared-cache pattern instead of re-fetching the same endpoint in multiple helpers.

Do not introduce duplicate fetches on the same request path just because each helper can fetch its own fallback independently.

This shared map is the request-scoped tier of the broader caching design; see *Caching Strategy* for how it relates to the cross-request TTL caches and the persistent `state` caches.

### 3. Hot paths are strict change zones

Some methods have large blast radius and must not gain new fetches casually. They are not equally sensitive:

**Hardest change zones** — these run on common refresh paths or have broad fan-out across the app:

- `buildSharedCache()` — runs on every dashboard and health request
- `getAlertSignals()` — feeds alert content across multiple tabs and endpoints
- `apiLive()` — called by the frontend when the user presses a resource tile's Refresh button; nothing calls it on a timer

**High blast radius** — these run on common tab loads and already contain multiple HTTP calls; new additions need justification but are not forbidden:

- `getDashboardData()` and `getHealthData()` — called on every open of those tabs; the dashboard also rebuilds about every 2 minutes in the background while the UI is open (see *Tier 1*)
- `apiNetwork()` / `getNetworkData()` — narrower than Dashboard/Health, but still substantial and easy to bloat

Any new fetch added to any of these must satisfy all of the following:

- broad enough value to justify running on that path
- safe to fail closed without breaking the endpoint
- bounded enough not to materially slow routine refreshes
- not better isolated to a narrower endpoint or tab-specific payload

If a new data source is unstable, expensive, or poorly understood, keep it out of shared alert generation and out of live-refresh paths.

### 4. Reuse existing UI primitives

New UI should use the existing card, metric, badge, and table helpers unless there is a real reason not to.

Prefer:

- `tbl()` over one-off sortable/filterable table implementations
- existing badge classes over new isolated color systems
- existing card structure over ad hoc blocks
- existing API response shapes where a nearby tab already exposes the same concept

Small visual duplication is acceptable. Structural duplication of logic is not.

**`tbl()` volume policy:** When a data source can return an unbounded number of rows, decide before merging whether to cap the list. Some tables should show every row regardless of count; others should be capped for UX reasons. This is not a default — discuss with the project owner which applies. If a cap is used, `slice(0, N)` in the SPA before passing to `tbl()` is the correct place to apply it.

**Variable shadowing in `tbl()` renderers:** The global `h()` function (HTML escaping) is used inside column renderer callbacks. Avoid naming any arrow-function parameter `h` in the same scope — the shadowing is silent and will produce unescaped output or incorrect behavior. `.then(h => {...})` is a common offender. Use `hist`, `data`, `resp`, or any other name.

## Patterns To Avoid

In addition to the repo-wide patterns-to-avoid list, these are Hub Inspector specifics:

- raw `httpGet` calls in feature logic when a wrapper covers the case
- new endpoint-specific error contracts when the wrappers already define the norm
- duplicate fetches of the same endpoint within a request path
- adding experimental or expensive fetches to `getAlertSignals()` or `apiLive()`
- pushing backend parsing and compatibility logic into the SPA
- computing derivable data hub-side that the SPA can compute trivially — sorts, top-N, set differences, snapshot diffs, threshold-based severity, HTML cleanup, percentage rollups
- blocking hot paths (`apiLive()`, `getAlertSignals()`, `buildSharedCache()`) on data that does not change between ticks
- hub-side string templating or HTML assembly when the SPA owns rendering
- one-off tables when `tbl()` is sufficient
- "cleanup" refactors that ignore Hubitat platform constraints already accepted by the project

## Accepted Architectural Tradeoffs

These are deliberate tradeoffs, not accidental debt to "fix" blindly:

### Some large methods are acceptable

Not every long method is a design failure. In this codebase, some pipelines are intentionally end-to-end and coherent. Split only when the split reduces duplication or blast radius, not just to satisfy a style preference.

### Audit internals use a different cost model

The device audit path is allowed to do heavier work because it is explicitly user-triggered and infrequent. Do not copy audit-time behavior into dashboard, health, or live-refresh paths.

This relaxed budget applies to *collection* — per-device `fullJson` fan-out, async orchestration, the radio-state enrichment phase. It does not extend to *post-processing*: sorts, indexes, mode computation, top-N selection, and cross-reference assembly should still move to the SPA where practical, even on the audit path.

### Some UI/report duplication is tolerated

There is known duplication between the SPA and the audit report rendering. That is an accepted compromise under current platform constraints. Do not expand that duplication casually, but do not destabilize working code for purity alone.

## What Counts As Architecture Regression

Treat these as regressions even if the feature "works" locally:

- a shared endpoint path now fetches the same hub resource multiple times per request
- a new unstable hub endpoint is added to alert generation or other hot paths
- a feature bypasses the wrapper/error-normalization layer
- `hubMapRequest()` is used for an endpoint that returns a JSON array
- the SPA learns raw payload quirks that should have been normalized server-side
- raw ISO offset date strings are passed to the SPA as display fields
- a new cache grows without expiration or invalidation
- the same logical payload shape is duplicated across endpoints and drifts
- a new UI feature reimplements table or card behavior already covered by shared helpers
- hub-side computation of values that depend only on data already in the same response payload — those should be derived in the SPA
- new sorting or top-N selection done in Groovy when the SPA already sorts or filters the same column via `tbl()`
- hub-side string/HTML/markdown assembly when the SPA owns rendering for the same surface
- a background job that evaluates thresholds, or any path that emits events, notifications or child-device state (see *Scope*)

## Change Design Rules

When adding a feature, decide where it belongs before writing code.

### Add a new `/api/*` endpoint

Before adding a route, decide which category it belongs to (see *API Endpoint Boundaries* above and the repo-wide guide):

1. Does it own state, perform a write, or run orchestration? → app-owned. Add to the matching section in `mappings { }`.
2. Does it fetch and join multiple hub resources, or normalize a single hub payload the SPA should not learn? → aggregator. Add to the aggregator section in `mappings { }` and a one-line rationale comment on the action method explaining what the SPA cannot do directly.
3. Is it a pure passthrough over one hub endpoint? → do not add it. Fold the data into an existing aggregator, or leave the hub endpoint for the SPA to fetch directly under a future admin-session mode.

Do not add a new route just because the data is hub-side. The Groovy layer earns its place by aggregation, normalization, persistence, or orchestration.

### Add a new hub endpoint fetch

Default approach:

1. Add a path constant near related constants
2. Add a focused fetch helper near similar helpers
3. Normalize the payload there — including converting any date strings to epoch milliseconds
4. Decide whether the data belongs on a narrow endpoint or a shared request path
5. Add regression coverage in the API test script if the contract changed

Do not jump straight from a raw endpoint to a tab renderer.

### Add a new field to an existing API response

Ask:

- is this field derived from data already fetched in the same request?
- should the payload shape be shared with another endpoint that exposes the same concept?
- does this belong in a hot path or a tab-specific payload?

If the field is only for one tab and fetches risky data, keep it on that tab's endpoint path.

### Add a new card or table to the SPA

Default approach:

1. For each new field, decide whether it is *irreducible* or *derivable*:
   - **Irreducible** — comes from a hub HTTP call, requires normalization, or requires a cross-endpoint join only practical hub-side. These belong in the Groovy payload.
   - **Derivable** — computed from data already in the response (sort order, top-N, ranks, set differences, threshold-based severity, formatted strings, percentages, indexes). These belong in the SPA renderer.
2. Add irreducible fields to the Groovy payload; normalize/shape there, including date-to-epoch conversion. Reuse existing payloads or extend a nearby endpoint instead of inventing a new one.
3. Compute derivable fields in the SPA at render time. `tbl()` already handles per-column sort and filter — do not pre-sort hub-side just because you can.
4. Render with existing card helpers (`mc()`, `ni()`, etc.).
5. Use `tbl()` for table behavior unless the UI truly needs a simpler static table.
6. If the data source is unbounded, discuss row-cap policy with the project owner before merging.

The UI should rarely be the place where event names, raw dates, or cross-endpoint joins are invented — but it is the right place for sorts, top-N, threshold-based styling, and other pure derivations from the response payload.

## Pre-Merge Checklist

Before pushing a feature, answer these:

- Does this change add any new `/api/*` routes?
- If yes, does each route own state, aggregate, or normalize — or is it a pure passthrough that should not exist?
- Is each new route placed in the correct category section in `mappings { }`?
- Does this change add any new hub endpoint fetches?
- If yes, is each fetch using the correct wrapper for its response shape?
- If an endpoint returns a JSON array, is `hubRequest()` used instead of `hubMapRequest()`?
- Does any new fetch run on Dashboard, Health, Alerts, or Live paths?
- If yes, is the blast radius justified and is failure guaranteed to degrade safely?
- Does the change duplicate data already available through a request-scoped shared map?
- Is payload normalization happening in Groovy instead of the SPA?
- Are all timestamps converted to epoch milliseconds before reaching the SPA?
- Is the UI reusing `tbl()`, existing cards, and existing badge/metric patterns?
- If `tbl()` is used on potentially unbounded data, has the row-cap question been discussed?
- Does any new cache have explicit expiration and invalidation behavior?
- If API/UI contract changed, were both `CODE_VERSION` constants (Groovy and HTML) bumped in lockstep?
- Did `tests/test-hub-inspector-api.sh` gain or update coverage where needed?
- Would this change still behave acceptably if the new endpoint timed out, returned an empty payload, or changed shape slightly?

If any answer is "no" or "not sure," the design should be revisited before merge.

## Relationship To Other Docs

- [`/ARCHITECTURE.md`](../../ARCHITECTURE.md): repo-wide Hubitat development principles and platform constraints
- `README.md`: user-facing behavior, installation, features, and REST API overview
- `CODE_REVIEW.md`: review findings, debt ledger, and rationale for accepted tradeoffs
- `ARCHITECTURE.md` (this file): contributor rules for safely extending Hub Inspector

Keep all four aligned, but do not collapse them into one document.
