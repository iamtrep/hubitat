<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat Testing Guide

This document captures how apps and drivers are tested in this repository, and codifies the conventions that make tests agent-runnable as part of a closed-loop write/push/test/fix workflow. Per-project test plans (for example, [`apps/HubInspector/tests/TEST_PLAN.md`](apps/HubInspector/tests/TEST_PLAN.md)) build on this one and add the specifics of their own coverage targets.

Treat this guide as the default. The closed-loop contract in §1.1 is not negotiable: tests that don't satisfy it can run but are not part of the loop.

The guide is organized like [`ARCHITECTURE.md`](ARCHITECTURE.md): **Common** conventions that apply to anything tested here, then **Apps**-specific guidance with the five test modes and the tiered bar for new code, then **Drivers**-specific guidance, then **Patterns To Avoid**.

Automation apps — the ones that subscribe to device events, run logic, and emit synthesized state — get priority attention in this guide. They directly affect user experience and frequently replace or augment built-in apps, which makes regressions in their behavior more user-visible than regressions in computation-heavy or UI-heavy apps. The lead tier in §2.1 reflects that priority.

**Hubitat platform reference.** Platform mechanics — lifecycle methods, Maker API, virtual device creation — are covered in [`ARCHITECTURE.md`](ARCHITECTURE.md) and the official Hubitat documentation. This guide does not duplicate that material; it focuses on test conventions, the closed-loop contract, and the patterns that work in this repo.

## 1. Common

### 1.1 The closed-loop contract

A test is "agent-runnable" — usable in a write/push/test/parse/fix loop without human glue — when it satisfies all of the following.

- **Single invocation.** Runnable from a project-relative path with no positional setup, using the mode's standard runner:
  - `bash <project>/tests/test-*.sh [@hubname] [<instance-id>]` for bash tests
  - `node <project>/tests/test-*.js` for JavaScript unit tests
  - `pytest <project>/tests/test_*.py` for Python tests

  All other arguments are optional and have defaults.

- **Hub selection via `.hubitat.json`.** Never hardcode IPs. Default to `default_hub`; accept an `@hubname` prefix to override. Credentials come from the config; no flags or env vars for connection details. To set it up, copy `.hubitat.example.json` to `.hubitat.json` at the repo root (it is gitignored) and fill in your hubs. Tests need Python 3; tests that capture logs or events also need the `websockets` package, used by `scripts/lib/logsocket.py` and `scripts/lib/eventsocket.py`.

- **Self-discovery of installed app instance.** Auto-locate the app under test via `GET /hub2/appsList` by `appTypeName`; accept an explicit instance ID as the second positional argument as a fallback.

- **Exit-code semantics.** The agent loop branches on these.
  - `0` — all assertions passed.
  - `1` — one or more assertions failed.
  - `2` — couldn't run at all (config missing, hub unreachable, fixture absent).

- **Output format.** Four canonical labels, written by `ok`/`fail`/`warn`/`info` helpers:
  - `[PASS]` — single passing assertion.
  - `[FAIL]` — single failing assertion.
  - `[WARN]` — soft warning, does not fail the test.
  - `[INFO]` — informational context.

  End every run with a one-line summary: `N passed, M failed, K warnings`. Color codes are optional; the labels are required because they are what the agent parses.

- **Idempotent setup/teardown.** Re-runnable back-to-back with no manual reset. Reset state explicitly at the start of the test; do not rely on a clean slate.

- **No production mutation.** Tests run against dedicated test app instances and virtual test devices. Never reconfigure a production app instance to run a test.

- **Bounded wall-clock.** Every test states an upper-bound runtime in its header comment. The `RUN_SLOW_TESTS=1` environment variable gates anything over ~30s.

The contract applies to Modes 1–4 (see §2.1). Mode 5 (in-hub stress apps) is the documented exception: hub-log output and a manual button press to start. The log-assertion helper and the button press that bring Mode 5 into the loop both exist (§2.4); no stress app has a wrapper script using them yet (§2.1, Mode 5). Log assertion is the larger lever, because it lets *any* test assert on log content, which is the main observability surface Hubitat exposes.

### 1.2 Snapshot-diff regression

For undocumented hub endpoints whose schema may shift between firmware versions, commit a JSON snapshot under `<project>/tests/snapshots/<endpoint-name>.json`. The test asserts the live response matches the snapshot structurally (key set, value types). Schema additions are tolerated by default; schema removals fail.

A refresh procedure must be documented next to the snapshot — typically a `--save-snapshots` flag on the test script. Canonical example: [`tests/test-endpoint-schemas.sh`](tests/test-endpoint-schemas.sh) checks the app tree, app status and app configuration endpoints against `tests/snapshots/`; `bash tests/test-endpoint-schemas.sh --save-snapshots` rewrites the snapshots from the current live response.

### 1.3 Test rig hygiene

- **Names.** Every test device and app instance starts with `test-<project>-` when the rig stays on the hub, or `zz ` when it is a throwaway. Label an app instance before configuring it: until then it logs under its type's name. Log Monitor's "Exclude device and app names" setting (e.g. `(?i)\bzz|\b(test|tester|probe|mock)\b`) then keeps their errors out of notifications.
- **Virtual test devices.** One device per logical test input or output.
- **Dedicated Maker API instance for tests.** Keeps test devices out of any production Maker API instance and isolates token leakage.
- **Dedicated test app instance.** Install the app under test in a separate instance with test-friendly timing (e.g. `grace=0`, short verify delays). Never reconfigure a production instance for a test run.
- **Stable references across runs.** Discover devices and app instances by name or label, not by hardcoded numeric ID. IDs change between hubs and after reinstall.

### 1.4 A test must be able to fail

- **Check a new test by removing the behaviour.** Delete or break the line under test and run the test: it must fail. A case that asserts the value its own setup wrote passes with the behaviour removed.
- **A step that could not run fails the case.** A setup, action or await step that failed is not a warning: the assertions after it may hold for the wrong reason.
- **Cases do not depend on the case before them.** Each sets the state it needs.
- **The unit under test is the code as shipped.** A unit test of Groovy logic extracts the methods from the shipped file and runs those, not a copy (Mode 4, extraction variant).

### 1.5 Where tests live

- `<project>/tests/test-*.sh` — project-scoped test scripts (integration, behavior, snapshot).
- `<project>/tests/test-*.js` — pure-JavaScript unit tests, `node`-runnable.
- `<project>/tests/snapshots/` — committed JSON snapshots for §1.2.
- `<project>/test_*.py` or `<project>/tests/test_*.py` — Python unit tests, pytest convention.
- `apps/tests/` — tests of the apps that sit at the top of `apps/` without a folder of their own (specs, scripts and unit tests), and the in-hub stress and diagnostic apps of Mode 5. An app with its own folder keeps its tests in `<project>/tests/`.
- `drivers/tests/*Test.groovy` — paired test drivers (companion drivers that drive the behavior of another driver under test).
- `<driver>/tests/*Tester.groovy` — field tester apps (§3), with their wrapper script, helper tests and device mock alongside.

The repo-root `tests/` directory is reserved for cross-project tooling.

[`TEST_COVERAGE.md`](TEST_COVERAGE.md) lists every app, driver and integration with its tests; update it in the same commit as a new test.

## 2. Apps

### 2.1 The five test modes (behavior first)

Each mode below has a purpose, a canonical example to mimic, and notes on how it fits the closed-loop contract.

#### Mode 1 — Behavior tests (lead tier)

**Purpose:** verify automation apps that subscribe to device events, run logic, and emit synthesized state or commands. The most user-visible category, and the one this guide prioritizes.

**Pattern:** virtual test devices created via `POST /device/save`; a dedicated Maker API instance fronting them; a dedicated installed instance of the app under test, configured with the test devices and test-friendly timing; a test script (bash + Python or bash + curl) driving the cycle `reset() → action() → wait() → verify()`.

**Canonical example:** [`apps/sensors/tests/test-sadc.sh`](apps/sensors/tests/test-sadc.sh), generated from [`apps/sensors/tests/spec-sadc.yaml`](apps/sensors/tests/spec-sadc.yaml). The spec documents the test. The generated script holds the spec's data and calls the shared harness, [`scripts/lib/behavior_harness.py`](scripts/lib/behavior_harness.py), which fails a case when the hub refuses a step, when a capture socket closes early, or when the app logs an unexpected warn or error.

The spec maps directly onto the procedure below — for [`apps/sensors/SensorAggregatorDiscreteChild.groovy`](apps/sensors/SensorAggregatorDiscreteChild.groovy) (SADC), which aggregates discrete sensor values across N inputs into a single virtual output device:

- Setup
  - Create 3 virtual contact sensors: `test-sadc-in-1`, `test-sadc-in-2`, `test-sadc-in-3`.
  - Create 1 virtual contact sensor: `test-sadc-out` (the aggregated output).
  - Create a dedicated Maker API instance: `test-sadc-maker`, add all 4 devices to it.
  - Create a dedicated SADC instance: `test-sadc-app`, configured to aggregate `capability.contactSensor` on the 3 inputs into `test-sadc-out`, watching `contact == open`.

- Test cases
  - **All-closed baseline.** Force all 3 inputs to `closed` via Maker API; wait 2s; assert `test-sadc-out.contact == closed`.
  - **Single-open propagation.** Drive `test-sadc-in-1` to `open`; wait 2s; assert `test-sadc-out.contact == open`.
  - **Idempotent reset.** Drive `test-sadc-in-1` back to `closed`; wait 2s; assert `test-sadc-out.contact == closed`.

- Exit code: `0` if all asserts pass, `1` if any fails, `2` if config or hub setup fails.

**Closed-loop notes:** every attribute-level expectation is observable through the Maker API (`GET /apps/api/{appId}/devices/{deviceId}` returns the current attribute value). On top of that, every generated Mode 1 test opens a `LogCapture` window around each case and an implicit guard fails the case if the app under test emitted any unexpected warn/error log line — so an exception or unintended warning surfaces as a `[FAIL]` even if the attribute assertions still hold. Specs can opt out per-case via `allow_warnings: true` or whitelist patterns via `allow_log_patterns: [regex]`. For apps whose *primary* behavior shows up only in logs, write spec assertions against `LogCapture` directly using the same helper.

**Late-firing observations.** A case may assert on a log line or event that fires well after the action (a scheduled `runIn` callback, emergency timer, or debounce): set `wait_seconds` to cover it. Prefer `assert_events` where the app changes a device, since a capability event's shape is steadier than log wording. Earlier advice here to avoid late `assert_logs` traced back to a capture-client bug that dropped every message after a quiet gap of a few seconds; it is fixed, and late log assertions are reliable.

**Declared time.** Every duration a spec declares (`command_spacing_seconds`, `setup_wait_seconds`, `wait_seconds`, an `await`'s `timeout_seconds`) is time that passes in the scenario, and the harness sleeps through it. A caller that runs the tests against a target whose clock it controls can give the harness a clock of its own (see `extension()` in `scripts/lib/behavior_harness.py`); a spec means the same there. Space steps only for a reason the scenario has (a rate, a debounce, a minimum on or off time, a device's own delay, a sensor going quiet) and say which in a comment: the hub does not coalesce same-device events a second apart (`docs/hubitat-platform-events-state.md`).

#### Mode 2 — API integration tests

**Purpose:** validate apps that serve an OAuth-gated `/api/*` surface (HubInspector, Multi-Hub Inventory) end-to-end against the real hub.

**Pattern:** bash + embedded Python heredoc. The bash wrapper reads `.hubitat.json`, parses `@hubname` and instance-id args, and pipes the hub/instance metadata into a Python script that performs the actual assertions. Outputs `[PASS]`/`[FAIL]`/`[WARN]`/`[INFO]` to stdout and an exit code per the contract.

**Canonical examples:**
- [`apps/HubInspector/tests/test-hub-inspector-api.sh`](apps/HubInspector/tests/test-hub-inspector-api.sh) — 170+ assertions across every API surface, ground-truth comparison against raw hub endpoints.
- [`apps/MultiHubInventory/tests/test-multi-hub-inventory-api.sh`](apps/MultiHubInventory/tests/test-multi-hub-inventory-api.sh) — the peer-list and peer-proxy endpoints of an app that serves data from several hubs.

**Closed-loop notes:** these are the most mature tests in the repo and define the bash-wrapper-around-Python idiom that newer tests should mimic. Discovery via `/hub2/appsList` by `appTypeName` is the convention; pass an explicit instance ID as the second positional arg if discovery fails.

#### Mode 3 — Pure-JS unit tests

**Purpose:** cover the pure rendering/parsing/formatting helpers in SPA `.html` files (HubInspector's `hub_inspector_ui.html`), which have no test coverage by default.

**Pattern:** copy the helpers out of the HTML into a standalone `.js` file with a header comment pointing at the source line range, write a tiny `ok`/`fail`/`section` harness, run with `node`. A browser-runnable variant is sketched in HubInspector's `TEST_PLAN.md` Phase D; it was not built.

**Canonical example:** [`apps/HubInspector/tests/test-diffStats.js`](apps/HubInspector/tests/test-diffStats.js).

**Closed-loop notes:** exit code is `0` if all pass, `1` if any fail. Labels are `[PASS]`/`[FAIL]` per the contract. The copy from HTML to `.js` is a deliberate trade — keeping the helpers Node-runnable is worth the manual sync.

#### Mode 4 — Python mirror tests

**Purpose:** test pure Groovy logic (classifiers, parsers, normalizers) by mirroring the logic into Python and unit-testing it there, where the toolchain is friendlier and the test loop is faster.

**Pattern:** Python file with a comment header pointing at the Groovy source line range it shadows; `pytest` or a `__main__` harness; assertions on the mirror, periodic manual cross-check against the Groovy.

**Canonical examples:**
- [`apps/HubInspector/tests/test_classification.py`](apps/HubInspector/tests/test_classification.py) — mirrors the `INTEGRATION_TABLE` classification logic.

**Closed-loop notes:** when the Groovy is the source of truth and the Python mirror drifts, the mirror is wrong by definition. Keep the source-line-range comment in the mirror up-to-date; periodic review is a code-review concern, not an automated one.

**Extraction variant (no mirror, no drift):** when the Groovy method is *self-contained* — it computes from its arguments and standard library only, calling no app-context helpers (`hubRequest`, `log*`, settings, `state`, etc.) — brace-extract it from the shipped `.groovy` and run the real method under `groovy`, the same way Mode 3 extracts named JS functions from the SPA HTML. This binds to shipped code instead of shadowing it, so there is no mirror to drift. Prefer it over a Python mirror whenever the method qualifies; fall back to the mirror when the logic is entangled with app context. Canonical example: [`apps/HubInspector/tests/test-zwave-mesh-quality.groovy`](apps/HubInspector/tests/test-zwave-mesh-quality.groovy) — extracts `extractZwaveMeshQuality` / `extractZwaveMessageCounts` and asserts the route-change normalization against a synthetic fixture (no hub, no Long Range hardware). Run: `groovy apps/HubInspector/tests/test-zwave-mesh-quality.groovy`.

#### Mode 5 — In-hub stress / diagnostic apps

**Purpose:** workloads where running outside the hub JVM defeats the purpose — async-HTTP concurrency, UDP latency under load, file-manager API throughput.

**Pattern:** a Hubitat app that *is* the test. Installed temporarily, started by a button press in the app's UI, output goes to hub logs. Removed when testing is complete.

**Canonical examples:**
- [`apps/tests/asyncHttpStressTest.groovy`](apps/tests/asyncHttpStressTest.groovy) — overlapping `asynchttpGet` calls.
- [`apps/tests/udpStressTest.groovy`](apps/tests/udpStressTest.groovy) — UDP round-trip latency under load.
- [`apps/tests/fileManagerTests.groovy`](apps/tests/fileManagerTests.groovy) — file manager API benchmark.

**Closed-loop notes:** Mode 5 historically did not satisfy the contract — button press was manual and output was hub-log only. With a button press being a single `POST /installedapp/btn` call and `LogCapture` available (see §2.4), a wrapper script can now drive the in-hub app and assert structurally on its log output. No existing Mode 5 app has been refactored to a wrapper-driven test yet; doing so is what brings each stress app into the loop.

### 2.2 The tiered bar — applies to new or significantly-changed code only

Pre-existing artifacts are not required to retroactively meet this bar.

| Artifact | Required mode(s) |
|---|---|
| Automation / behavior app (subscribe → logic → emit) | Mode 1 |
| App with an OAuth-served `/api/*` surface | Mode 2 |
| App with a UI bundle (SPA, dashboard HTML) | Mode 3 |
| App with significant pure Groovy computation | Mode 4 |
| Zigbee, Z-Wave or BLE driver | Unit tests of the parse and command logic (§3); a field tester app when the device is at hand |
| Cloud or LAN driver | Unit tests of its response parsing; Mode 1 through its parent app where there is one |
| Virtual or helper driver | None required |
| Integration (parent app with child drivers) | Unit tests of the parent's parsing and outage handling; Mode 1 against the service only where a test account exists |
| Stress / diagnostic app | Exempt — the app itself is the test |

A single app may need multiple modes. HubInspector has Modes 2, 3 and 4; what is still planned is tracked in its own `TEST_PLAN.md`.

### 2.3 Per-project `TEST_PLAN.md` convention

When a project has phased coverage targets — multiple test modes in flight, gaps to close on a schedule — it gets a `TEST_PLAN.md` next to its tests. The plan tracks phases with a status column (`Done` / `In-progress` / `Planned`) and references the modes by their numbers from this guide.

Canonical example: [`apps/HubInspector/tests/TEST_PLAN.md`](apps/HubInspector/tests/TEST_PLAN.md) — Phase A (Mode 2, shipped), Phase B (audit report structure, not built), Phase C (snapshot capture and diff, not built), Phase D (Mode 3 SPA unit tests, partly shipped).

### 2.4 Log capture and button press

The log and event capture helpers live in `scripts/lib/` (`LogCapture`, `EventCapture`). A button press is a single `POST /installedapp/btn` call with the button name; see `docs/hubitat-internal-apis-apps.md`.

## 3. Drivers

Most drivers in this repo need no automated tests. Five options when one is warranted.

However a driver is exercised, there are **two harness mechanisms** for driving it — orthogonal to the five options below:

- **Maker API (black-box)** — create a standalone device of the driver, expose it via a dedicated Maker API instance, then call commands (`GET /apps/api/{app}/devices/{id}/{command}`) and read attributes (`GET /apps/api/{app}/devices/{id}`) from outside. Reaches only declared commands and published attributes, not `parse()` or internal helpers. Production-representative invocation path; prefer it when the command/attribute surface is what's under test.
- **Child-device test app (white-box)** — a parent test app creates the driver-under-test as a *child* device and can call *any* public method on it (including `parse(String description)` and other non-command entry points) plus `updateSetting()` to configure its preferences. The only way to inject protocol fixtures or reach paths not exposed as commands; the `TestFixtureManager` option below builds on it.

- **Non-trivial behavior.** State machines, retry logic, OAuth refresh chains. Use Mode 1 with a paired test driver alongside — a companion driver that emits the events or returns the responses the driver under test needs to react to. Example: [`drivers/tests/StubbornThermostat.groovy`](drivers/tests/StubbornThermostat.groovy), a virtual thermostat that ignores the next N setpoint commands, used by HVAC Scheduler's retry test.
- **Pure helpers.** Parsers, formatters, computed transformations. Qualify for Mode 4 (Python mirror) when the helper has enough cases to be worth testing. Most don't.
- **Protocol-driven drivers we own** (Zigbee / Z-Wave / BLE — Sinope, BTHomeV2-Motion, IKEA-Blinds, XfinityContactSensor and similar). Mode 1 is possible without a paired test driver, by leveraging a Hubitat capability: a parent app can call any method on a child device, including `parse(String description)`. A `TestFixtureManager` app creates the driver-under-test as a child device and exposes Maker-API-callable commands that wrap `child.parse(...)` with crafted protocol fixtures. The driver's `parse()` runs against the fixture, emits attribute events, and the test asserts on those via the existing `EventCapture` / `LogCapture` primitives. The same fixture-app pattern lets *app* tests run against a real driver (instead of a parallel test driver) when integration with the real driver's event surface is what's being tested. **Parked — not yet built.** Pick this option when a specific driver accumulates enough regression history to justify it, or when an app test needs the real driver's exact event sequencing/format. Out of scope for drivers we don't own (third-party / community) and for polling/cloud drivers that have no `parse()` entry point — see the next bullet.
- **Polling / cloud-service drivers** (VisiblAir, EnvironmentCanada_AQHI, Hilo and similar). The input is HTTP responses, not `parse()`, so test against an off-hub **mock service**: the driver runs on a real hub with its URLs pointed at a small server that serves crafted replies, errors and event streams per case. The mock is a dev tool and does not ship with the driver; re-check it against the real service when the API changes.
- **LAN devices that differ by model** (Android TV Remote, and candidates such as a Samsung TV driver). The driver talks to a device we can't buy every model of, and the people who hit a problem own the model we don't. Use a **field tester app**: one app that is both our regression test and the probe a user runs on their own hub to produce a report for the forum. Canonical example: [`drivers/androidtv/tests/AndroidTVRemoteTester.groovy`](drivers/androidtv/tests/AndroidTVRemoteTester.groovy), with its script [`test-live-tv.sh`](drivers/androidtv/tests/test-live-tv.sh), helper tests [`test-tester-helpers.groovy`](drivers/androidtv/tests/test-tester-helpers.groovy) and mock [`mocktv.py`](drivers/androidtv/tests/mocktv.py). What makes it work:
  - **Two front ends.** A Run button and a read-only report box for users; OAuth endpoints (`/run`, `/status`, `/report`, `/abort`) and a wrapper script with `[PASS]`/`[FAIL]` lines and exit codes 0/1/2 for us (§1.1). Script access is an off-by-default toggle: turning it on enables OAuth on the app's code over loopback and makes a token, turning it off revokes the token, so a user's install exposes no endpoint.
  - **Judge the device and the driver.** Each test records what the device sent, from the driver's trace lines read over loopback (`/logs/past/json`), and what the driver made of it, from the device's events. Subscribe for the run only, with `filterEvents: false`, so repeated values after a reconnect arrive too. Checking only the device's messages misses the driver bugs users report.
  - **An expectations table.** Keyed by test and field, it states what the driver assumes; a field outside it is a difference. Each field is marked as judging the device or the driver, so the report says "box differs" for a model quirk (often harmless, kept visible as a warning) and "driver differs" for a bug (a failure).
  - **Failure paths still report.** Most user problems are in setup (pairing, connecting). A device that isn't set up gets a probe of how far setup gets; one that won't connect gets a result with the driver's first error and the trace. A tester that refuses to run there is useless where it is needed most.
  - **A report safe to post.** Named fields only (an allowlist), trace lines only under tests that differ, and IP addresses, PEM blocks and long hex strings masked. Nothing leaves the hub; the user copies the text.
  - **Runs as scheduled steps.** Each step sends a command and waits for a log pattern or event with a time limit, re-reading the log at a gap no shorter than the last read took. No long pauses. A timeout is an observation, not an abort. Disruptive tests (power cut through a smart plug, long standby, a pairing dialog on screen) are opt-in.
  - **Leave things as found.** Cleanup on finish, Abort, error or hub restart restores what the run changed: the driver's logging settings (set with `tv.updateSetting`, which does not run the driver's `updated()`), the device's power state, the plug. Turn trace back on before every step, since the driver's own `logsOff` can fire mid-run, and note the affected test in the report.
  - **Start at once after a code update.** The Run button and `/run` re-initialize synchronously on a version change; the usual `runIn(1, "updated")` from `checkVersion()` would abort the run they just started.
  - **Pure helpers tested off the hub.** Log-line parsing, masking, the per-test evaluators, the expectation check and the report formatter are self-contained methods, tested with the Mode 4 extraction variant.
  - **An external mock of the device.** A small server off the hub that speaks the device's protocol with a reference implementation's encoders, not our own, so the driver is checked against an independent implementation. Quirk flags (`MOCKTV_QUIRKS=ebox`) act out models seen in the field; each new model a report reveals becomes a flag. This mocks the device, not the hub (§4): the driver and tester still run on a real hub. The mock covers every difference path on the dev hub; a release still needs a full run against a real device.

  Shared code waits for a second tester: copy the pattern, then move the parts that held up (log reader, masking, expectations and report, step runner) into a library.

The tiered bar in §2.2 leaves drivers explicitly unrequired. The bar can tighten later if a particular driver category (e.g. OAuth-integration drivers) accumulates enough regression history to justify it.

## 4. Patterns to avoid

- Mutating production app instances from tests. Use dedicated test instances per §1.3.
- Tests with no exit-code semantics — scripts that print "ok" and exit `0` regardless of pass/fail. Agents cannot loop on these.
- Hardcoding hub IPs or device IDs. Use `.hubitat.json` and discovery.
- Implicit dependence on `default_hub`. Every test must accept `@hubname` even if it defaults to the configured default.
- Color-only output with no machine-readable `[PASS]`/`[FAIL]`/`[WARN]`/`[INFO]` labels. Agents parse labels, not ANSI escape codes.
- Snapshots committed without a refresh procedure documented next to them. A snapshot the user can't regenerate is a permanent regression.
- Skipping idempotent reset. A test that passes on the first run and fails on the second isn't a test, it's a one-shot.
- Mocking hub responses in integration tests. Run against a real hub — the value of integration tests is exercising the actual hub surface, including firmware quirks and undocumented behavior. Mocks erase that.
- Long blocking sleeps (>30s) without `RUN_SLOW_TESTS=1` gating. Default test runs must stay fast.

## 5. Per-project guides

Per-project test plans inherit from this guide. Existing plans:

- [`apps/HubInspector/tests/TEST_PLAN.md`](apps/HubInspector/tests/TEST_PLAN.md) — phased coverage for HubInspector: Mode 2 (done), audit report structure and snapshot diff (not built), Mode 3 SPA helpers (partly done).
- [`apps/HvacScheduler/tests/TEST_PLAN.md`](apps/HvacScheduler/tests/TEST_PLAN.md) — HVAC Scheduler, phases A to H: core, behavior, write check, HTTP API, parity with the built-in scheduler, importer, HVAC Interlock, occupancy.
- [`apps/SwitchedHeaterThermostat/tests/TEST_PLAN.md`](apps/SwitchedHeaterThermostat/tests/TEST_PLAN.md) — Switched Heater Thermostat, phases A to C: core, control behavior, fault behavior.

This section grows as more projects gain plans. The convention is one `TEST_PLAN.md` per project with phased coverage targets — see §2.3.

