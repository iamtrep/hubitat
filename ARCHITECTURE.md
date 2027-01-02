<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat Development Architecture Guide

This document captures architectural principles and platform constraints that apply across all Hubitat Groovy development in this repository — apps, drivers, and integrations alike. Per-project guides (for example, `apps/HubInspector/ARCHITECTURE.md`) build on top of this one and add the specifics of their own design.

Treat this guide as the default. Project-level guides may extend specific sections, but the platform constraints below are not negotiable: violating them produces silent failures or lost work.

### Reading the rules

Each rule ends with a line of the form *Rule:* `id` · level · applies to · checked by.

- **id**: fixed for good, never reused or renamed. Cite a rule by its id.
- **Level**, with the meanings of [RFC 2119](https://www.rfc-editor.org/rfc/rfc2119.txt):
  - **MUST**: an absolute requirement. Breaking it loses data, events or safety, leaks a secret, or harms other apps on the hub.
  - **SHOULD**: follow it unless there is a reason not to, and write the reason down (*Exceptions* below).
  - **MAY**: a pattern on offer.
- **Checked by**: `lint` (a script), `test` (a probe or a unit test) or `review` (a person or an agent reads for it).

[`ARCHITECTURE_CHECKLIST.md`](ARCHITECTURE_CHECKLIST.md) lists every rule on one page. `scripts/check-arch-rules.py` generates it and checks the rule lines.

Why a rule exists, where the reason is longer than the rule, is in the decision records under [`docs/adr/`](docs/adr/README.md).

**Reviews.** A change is reviewed before it is pushed, on the code it touches. A review of all code runs on request. In both, a MUST deviation is an error and a SHOULD deviation a warning. Existing code is brought to the rules when it is next changed or when a full review finds the deviation; there is no sweep.

**Exceptions.** A deliberate deviation is marked where it occurs, with the rule's id and the reason:

```groovy
runIn(delay, "recheck")   // arch:ok must-run-misfire: the next sensor event recomputes it
```

The marker goes on the line or the line above, or once at `definition()` for a whole file. A marker without a reason, or one that names an unknown rule, fails the check.

The guide is organized in three parts: **Common** principles that apply to anything built for Hubitat, then **Apps**-specific guidance, then **Drivers**-specific guidance. A companion file [`ARCHITECTURE_CANDIDATES.md`](ARCHITECTURE_CANDIDATES.md) holds lower-priority observations from the codebase review, kept aside for later reconsideration.

**Hubitat platform reference.** Platform mechanics — lifecycle methods, capabilities, app and driver metadata, OAuth, Zigbee helpers, etc. — are covered authoritatively at <https://developer.docs2.hubitat.com>. This guide does not duplicate that material. It focuses on project-specific conventions, workarounds for platform quirks, and failure modes that are easy to miss.

## Common

### Where a feature belongs

A driver speaks the device's protocol: commands in, attributes out. An app aggregates, derives values over time (energy cost, averages, an air-quality index), runs state machines and hands control to other automations through devices of its own. A new feature goes to the app or driver whose job it is, not to the one that happens to hold the data.\
*Rule:* `feature-owner` · SHOULD · apps, drivers · review — A feature goes to the code whose job it is

### Platform constraints

Several standard Groovy and Java patterns are blocked or behave differently in the Hubitat sandbox. Each platform rule here links to the section of the platform notes (`docs/hubitat-platform-*.md`) that holds the fact behind it, with its evidence mark as [`docs/EVIDENCE.md`](docs/EVIDENCE.md) describes, so the evidence lives in one place; `apps/tests/test-architecture-claims.sh` re-checks many of them. Re-run that test after each major firmware update. Statements without a link are project conventions.

- **`value.getClass()` is sandbox-blocked.** The hub rejects the code when it is saved, so a `try`/`catch` can't guard it. Use the global `getObjectClassName(value)` to get a runtime class name string. ([Object introspection](docs/hubitat-platform-sandbox.md#object-introspection))\
  *Rule:* `no-getclass` · MUST · apps, drivers · test
- **Change an `atomicState` collection by writing the whole value back** (or `atomicState.updateMapValue(key, mapKey, value)` in an app; drivers don't have it). In-place changes to an `atomicState` collection (`atomicState.m.k = v`, `atomicState.l << v`, or through a local alias) are lost, because `atomicState` hands back a copy. In-place changes to plain `state` collections persist, in apps and drivers, from every entry point ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field)). Key `state` maps by `id.toString()`: numeric keys come back as Strings, so `state.m[device.id]` misses after a reload.\
  *Rule:* `atomic-write-back` · MUST · apps, drivers · lint\
  *Rule:* `state-string-keys` · MUST · apps, drivers · lint — Key `state` maps by `id.toString()`
- **Pushing source code does not trigger `updated()`.** Updated Groovy takes effect immediately, but `updated()` and `initialize()` are not called. Subscriptions and `state` from the previous version persist until the user re-saves the app's preferences in the hub UI, and `@Field static` values are reset. ([What a code save runs](docs/hubitat-platform-sandbox.md#what-a-code-save-runs)) See *Version constants and code-push detection* below for the workaround.
- **`sendEvent()` deduplicates unless someone asks for repeats.** An unchanged value without `isStateChange: true` is not stored and not delivered to default subscribers. A subscriber that passes `[filterEvents: false]` receives every repeat, and the repeats are then stored too. ([Events](docs/hubitat-platform-events-state.md#events)) A consumer that needs every sample subscribes with `filterEvents: false`. Drivers call `sendEvent` on every device report, since the report shows the device is alive, and set `isStateChange: true` only for events that are new by nature, such as button presses. A value read by polling a cloud or LAN service is sent when the service shows that the device reported it: see [Cloud and LAN polling](#cloud-and-lan-polling).\
  *Rule:* `send-every-device-report` · MUST · drivers · review — A driver calls `sendEvent` on every device report\
  *Rule:* `state-change-only-when-new` · SHOULD · drivers · review — `isStateChange: true` only for events that are new by nature\
  *Rule:* `filter-events-false-for-samples` · SHOULD · apps · review — A consumer that needs every sample subscribes with `filterEvents: false`
- **Concurrent async HTTP calls are capped at 8 per app, and at 5 per destination host and port**. Calls beyond either limit queue and complete later; none are lost, and a call queued for one of the app's 8 slots starts its `timeout` only when it gets one ([HTTP subsystem](docs/hubitat-platform-http-lan.md#http-subsystem)). Code that fans out one request per device serializes behind the pool at scale. Prefer batched or aggregated endpoints.\
  *Rule:* `async-pool-limits` · SHOULD · apps, drivers · review — Prefer batched endpoints to one async request per device

### State tiers: `state`, `atomicState`, `@Field static`

Four storage options are available, with very different durability and cost:

- **`state`** — persisted to the hub database; committed when the method exits. Survives hub restarts. The default.
- **`atomicState`** — persisted to the hub database; committed on every write. Survives hub restarts, and a write survives the handler failing afterwards. ([Execution and concurrency](docs/hubitat-platform-events-state.md#execution-and-concurrency)) Use for flags another thread must see right away (scan progress) in apps. In a driver, a `state` write-back at method exit overwrites `atomicState` keys written after the method's first `state` access, so driver flags such as intentional-disconnect go in a `@Field static` concurrent map instead ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field)). It does **not** make a read-modify-write atomic: concurrent callbacks that each read a map, add a key and write it back lose entries in `atomicState` as well as `state`. ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field))\
  *Rule:* `driver-flags-in-field-static` · MUST · drivers · review — A driver's cross-thread flags go in a `@Field static` concurrent map, not `atomicState`
- **`@Field static`** — in-memory only, no database I/O. Survives across script executions within the same hub uptime, lost on hub restart, code push, and app/driver reinstall. It is shared by every instance of the app or driver type, so key per-instance entries by `app.id` or a scan ID. ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field)) Use for transient scan/orchestration state, request-scoped caches with a bounded TTL, and fast-path counters where DB writes would dominate the work. HubInspector uses this deliberately, with explanatory comments at the declaration site.\
  *Rule:* `field-static-key-by-instance` · MUST · apps, drivers · review — Key per-instance `@Field static` entries by `app.id`, `device.id` or a scan id

  Mark a `@Field static` field with `volatile` when it may be read or written by concurrent OAuth endpoint handlers. Without `volatile`, readers may see stale values across threads.\
  *Rule:* `field-static-volatile` · MUST · apps · review

- **A File Manager file** — stored outside the instance, so it outlives the app or device that wrote it and other code and the user can read it. For history, exports and data too large for `state`. There is no append and no lock: a write replaces the whole file, its cost grows with the file's size, and two writers at once lose rows without an exception. ([File Manager API](docs/hubitat-platform-sandbox.md#file-manager-api)) Keep one writer per file, and split a file that is appended to before it reaches about 1 MB.\
  *Rule:* `file-one-writer-bounded` · SHOULD · apps, drivers · review — A File Manager file has one writer and is split before about 1 MB

**Gathering results from concurrent async callbacks.** Collect them in a `@Field static` `ConcurrentHashMap` keyed by instance, using `put`/`putIfAbsent` (never `get` then `put`), count completions with an `AtomicInteger`, and write the result to `state` once when the last callback arrives. It keeps every result where a shared map in `state` or `atomicState` loses entries ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field)). A value that must survive on its own goes in its own top-level `state` key. The in-memory results are lost on a push or reboot, so the handler must tolerate an unfinished batch. HubInspector's device audit scan is the reference implementation.\
*Rule:* `no-shared-map-read-modify-write` · MUST · apps, drivers · review — Concurrent callbacks gather results in a `@Field static` concurrent map, not in one `state` map

Choosing the wrong tier is a real bug source: transient per-scan data in `state` causes unnecessary DB writes; concurrent callbacks sharing one map in `state` or `atomicState` lose entries; long-lived configuration in `@Field static` is lost on every reboot or push.\
*Rule:* `state-tier-fit` · SHOULD · apps, drivers · review — Pick `state`, `atomicState`, `@Field static` or a file by durability and cost

### Concurrency: when to use `singleThreaded`

Without `singleThreaded: true`, every entry point into an instance runs as soon as it arrives, in parallel with the others. The flag makes them take turns. It is cheap when turns are short and costly when they are long, so decide from the handlers, not by habit.

**What it serializes.** One execution at a time per app or driver **instance**; two instances of the same type still run in parallel. Every entry point takes part, in every combination: endpoints (`mappings`), scheduled handlers (cron `schedule()` included), async HTTP callbacks, device and location event handlers, button handlers, page renders and `updated()` in an app; commands (from an app or over HTTP), scheduled handlers, callbacks and LAN `parse()` in a driver; and a child device or child app calling into its parent (`parent.componentX()`). Zigbee `parse()` takes part too. Waiting calls run in arrival order. A call back into the instance from inside its own execution (the app calls its child device, which calls `parent.x()`) does not wait. ([`singleThreaded`](docs/hubitat-platform-events-state.md#singlethreaded)) The calling child's thread blocks in its `parent.x()` call while it waits, so a slow parent stalls every child that calls into it.

Inside a singleThreaded file, plain `state` is enough for anything written from callbacks, schedules and events, and `atomicState` only adds per-write DB cost. The flag does not cover `@Field static` data, which every instance of the type shares and reads in parallel (use `volatile` or a concurrent structure), files that other apps also write, or the `state` of a method that throws (it is dropped, flag or not).

**What it costs.** Nothing measurable while executions don't overlap. Every cost comes from waiting ([`singleThreaded`](docs/hubitat-platform-events-state.md#singlethreaded)):

- **Latency adds up.** A call waits for every call queued ahead of it. A polled UI or API endpoint feels each slow job or callback directly.
- **A call that waits more than 120 s is dropped.** It never runs: an event is lost to the app, a scheduled job is skipped, an endpoint client gets no reply. An instance can never have more than 120 s of handler time queued, whatever the source, and a hub restart alone can reach it. A flagged app must tolerate a dropped call (a cursor that only advances when a response is processed, a poll that runs again). Some calls can't be retried that way:\
  *Rule:* `single-threaded-tolerate-drop` · MUST · apps, drivers · review — A `singleThreaded` instance tolerates a call dropped after 120 s
  - **A safety action** (an emergency shutoff) waits behind every slow handler and can be dropped. Keep the instance's handlers short, add a retry (a check every minute while the risk lasts), or move the action to an unflagged child. Well Monitor's pump watchdog is the reference.\
    *Rule:* `safety-not-behind-queue` · MUST · apps, drivers · review — A safety action does not wait behind a `singleThreaded` queue without a retry
  - **The callback of a rotating-token refresh.** When a refresh token is single-use, the request spends the old one; a dropped callback never stores the new one, and the login is lost. Refresh such tokens with a sync call, inside the flagged execution that needs them.\
    *Rule:* `rotating-token-sync-refresh` · MUST · apps, drivers · review — Refresh a single-use token with a sync call inside the flagged execution
- **Waiting event handlers stall event delivery for the whole hub.** While about 40 events wait, every other app's event handlers start seconds late. Queued scheduled jobs do not do this.
- **Two flagged instances that call each other can hang until the 120 s drop** ([App endpoints and child apps](docs/hubitat-platform-apps.md#app-endpoints-and-child-apps)). A flagged app that calls its own endpoint synchronously waits until its HTTP timeout.
- **Time in a handler includes the wait.** A deadline checked against `now()` in a flagged handler counts the time the call queued, so a reply that arrived in time can look late. Measure from the event's or the frame's own time (Zigbee Workbench does).\
  *Rule:* `deadline-from-event-time` · SHOULD · apps, drivers · review — In a flagged handler, measure a deadline from the event's own time
- **Callers block too.** An app's command to a flagged driver, and a child's call to a flagged parent, wait on the caller's thread, which holds up the caller's own queue if it is flagged as well. A scheduled job queued behind the flagged instance itself holds no shared worker ([`singleThreaded`](docs/hubitat-platform-events-state.md#singlethreaded)), but a caller blocked in such a call holds its own, so a slow flagged callee holds one shared worker per waiting caller (see *Shared hub resources* below).
- **In-app tests that wait for the app's own handlers can't work.** In SensorAggregatorDiscreteChild, 21 of 43 tests failed because sensor events queued behind the test button *(observed 2.5.2.134)*.

**Use it** when an instance has several entry points that read, change and write back shared `state`, and its work fits easily in the budget: every handler short (tens of ms) and non-blocking, and the most calls that can arrive together times the longest handler far below 120 s and, for events, far below 40 waiting at once. These fit:

- Automation apps over a handful of devices that keep many `state` keys (HumidityFanController, SwitchMonitor, MirrorSwitch).
- Apps that write device attributes they also subscribe to (setpoints sent to a thermostat). The echo of the app's own write otherwise runs alongside the handler that sent it and the two overwrite each other's `state` ([`singleThreaded`](docs/hubitat-platform-events-state.md#singlethreaded)).
- A child app or child device that owns the contended state of a concurrent parent, so only that piece takes turns: HvacInterlockGroup is flagged, HvacInterlock is not.
- Zigbee drivers whose `parse()` uses `state`. Without the flag a device's radio messages are parsed concurrently, and in a driver each method that touches `state` writes the whole store back when it ends, so a burst of reports can undo each other's writes. `parse()` is short, so the flag costs nothing here.
- One app appending to its own small File Manager files: two writers to one file lose rows, and the flag keeps one writer per instance. Appends slow as the file grows (below), so rotate files before they reach a few MB.

**Leave it off** when any of these hold, and use an alternative below:

- **A handler blocks.** Sync HTTP, `pauseExecution`, long loops, and large File Manager writes ([File Manager API](docs/hubitat-platform-sandbox.md#file-manager-api)) make everything behind them wait. Use async HTTP first; if the call must stay sync, the instance should not be flagged.\
  *Rule:* `single-threaded-no-blocking` · MUST · apps, drivers · review — No `singleThreaded` on an instance whose handlers block
- **The instance is a fan-in point.** Integration managers and parents whose child devices call into them, apps subscribed to many devices that change together (a scene, a mode change), and apps serving a polled UI or API. One slow call stalls them all, and a burst of events can reach the hub-wide limit.
- **Two instances call each other.** Flag at most one side of a parent/child pair, the one that never calls the other synchronously while handling a call from it.\
  *Rule:* `single-threaded-one-side` · MUST · apps, drivers · review — Flag at most one side of a parent and child that call each other
- **The code calls its own endpoints, or tests wait on its own handlers.**
- **Radio drivers that block.** Zigbee `parse()` takes turns with commands and with other `parse()` calls under the flag, so a driver whose `parse()` or commands block (sync HTTP, long `pauseExecution`) holds its own radio messages back. Z-Wave is not measured.

**Alternatives, narrowest first.**

- **Start from the race, not the flag.** Name the key and the two entry points that can run at the same time and both read, change and write it back. In an app, a handler that overwrites a whole key (a flag, a timestamp, a status) is not a lost update; the last write wins, which is often what you want. In a driver it can be: concurrent handlers write the whole store back, so one can undo another's write to a different key. Then pick the narrowest fix below.\
  *Rule:* `name-the-race` · SHOULD · apps, drivers · review
- **In an app, replace whole keys, or give each writer its own top-level `state` key,** when the contention is one map or list and an occasional lost write is tolerable. Separate keys lose far fewer concurrent writes than one shared map; in a driver they give no protection ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field)).
- **Use `atomicState` in an app whose total state is small** (under about 10 KB: each write costs in proportion to the app's whole state) **and concurrent writers replace whole keys** rather than read, change and write back a shared map or counter. It keeps handlers concurrent and makes each write visible at once. It does not make a read-modify-write safe: a shared map in `atomicState` still loses concurrent writes. For that, use a `@Field static` concurrent structure or `singleThreaded`. In a driver, an `atomicState` write made after the method's first `state` access is lost ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field)), so keep cross-thread driver flags in a `@Field static` concurrent map keyed by `device.id`.
- **Use `@Field static` concurrent structures** for in-memory data, and when the app must keep handling work while slow calls are in flight: an app serving a polled UI or API, or one fanning out async calls whose callbacks should not queue behind each other. Keep the shared data in `ConcurrentHashMap`/`AtomicInteger`, change it only through their atomic methods, and write durable results to `state` at one point (see *Gathering results from concurrent async callbacks* above). HubInspector works this way. This data is lost on a push or reboot and shared across instances.
- **Queue the stateful work and drain it on one thread.** When many concurrent calls do a little stateful work each (a fan-in point), let them do the concurrent-safe part (matching, dedupe with `putIfAbsent`, counters) and add the rest to a `@Field static` `ConcurrentLinkedQueue`; whichever caller wins a `putIfAbsent` guard drains it, the others return at once, and the drainer checks the queue again after letting go so nothing is stranded (the serial-executor pattern in the `java.util.concurrent.Executor` docs). The drainer owns the runtime data in memory and writes snapshots with `atomicState` while it holds the guard: a `state` write is saved when its execution ends, and two executions can end in the other order. Batch slow work per pass (one file rewrite for many rows). LogMonitor is the reference.\
  *Rule:* `serial-drain-queue` · MAY · apps · review
- **Recompute from the source instead of accumulating.** A handler that reads the current device values and writes the derived result as whole keys has nothing to lose to a race; at worst a late writer leaves a slightly older result, which the next event corrects. Prefer it to counters and deltas kept in `state`.\
  *Rule:* `recompute-from-source` · SHOULD · apps · review

**Default for new code.** Evaluate the need. The platform's default is off, and the flag needs evidence to overturn it: name the key, the entry points that read, change and write it back, and what a lost write costs, then check the narrower alternatives above before reaching for the flag. One input device does not rule out a race (the app's own timers and handlers write the same keys), and two writers do not settle it either (an alternative may fit). Record the reasoning in a comment at the `definition()`. For existing code, fix the specific race with the narrowest option, and check the *Leave it off* list before adding the flag.\
*Rule:* `single-threaded-by-evidence` · SHOULD · apps, drivers · review — `singleThreaded` needs a named race, recorded in a comment at `definition()`

### Shared hub resources: hold workers briefly

Every app and driver on a hub shares the same few threads, and the platform does not stop one of them from taking all of
them. Code here is written as a good neighbour to everything else installed, built-in automations included.

**What is shared, and what happens when it runs out.**

- **Scheduled handlers run on about 30 workers for the whole hub, event handlers on about 40** ([Execution and concurrency](docs/hubitat-platform-events-state.md#execution-and-concurrency)). Page renders, endpoints, `/device/runmethod` and Maker API commands run on the HTTP request that triggered them instead; a driver command called from a scheduled or event handler runs on that handler's worker.
- **Nothing limits how long a handler holds its worker.** While all 30 scheduled workers are held, no other scheduled job on the hub runs and nothing is logged or counted in App stats until the handlers return; a 10-minute hold drew no excessive-load warning ([Scheduling and sun times](docs/hubitat-platform-events-state.md#scheduling-and-sun-times)). Logs → Running jobs (`/logs/json` `runningJobs`) is the only place a held worker shows.
- **A full pool loses one-shot jobs on firmware up to 2.5.3.146.** When every scheduled worker stays busy for more than about a minute, a `runIn`, `runInMillis` or `runOnce` job that came due meanwhile never runs. From 2.5.3.147 it runs late instead; the rules below hold for every supported firmware. A `schedule()` cron skips the missed fires and keeps its schedule. `misfire: "ignore"` on a one-shot makes it fire once, late, instead ([Scheduling and sun times](docs/hubitat-platform-events-state.md#scheduling-and-sun-times)).
- **A flagged instance drops calls queued past 120 s**, and about 40 waiting event handlers delay every app's events (see *Concurrency* above).

**Rules.**

1. **A scheduled handler, event handler, async callback or `parse()` returns within a few seconds.** Longer work becomes a chain of short steps, or async calls. No `pauseExecution` longer than about a second, none in a loop, and no loop that polls a `state` value, a flag or a device attribute until it changes.\
   *Rule:* `handlers-return-fast` · MUST · apps, drivers · review
2. **No sync HTTP on a shared worker,** except a driver command whose caller needs the result (*When sync HTTP is the right call*, case 2). An app that calls such a command from a scheduled or event handler counts the command's worst case against that handler. A page render is not a shared worker, so case 1 stands.\
   *Rule:* `no-sync-http-on-worker` · MUST · apps, drivers · review
3. **Every sync HTTP call sets a short `timeout`.** The default read timeout is 10 s, and a connect to an address that does not answer can hold the thread for minutes whatever the `timeout` ([HTTP subsystem](docs/hubitat-platform-http-lan.md#http-subsystem)).\
   *Rule:* `sync-http-timeout` · MUST · apps, drivers · lint
4. **Not every one-shot needs protecting.** Judge each `runIn`, `runInMillis` or `runOnce` by what its loss does. One whose loss heals within a bounded time (the next event the code already handles recomputes the state), or whose harm is cosmetic, diagnostic or confined to a developer tool, keeps the default.\
   *Rule:* `one-shot-default-ok` · MAY · apps, drivers · review — A one-shot whose loss heals by itself keeps the default
5. **A one-shot that must run passes `misfire: "ignore"`.** It must run when its loss stops periodic work for good (a chain that re-arms itself) or leaves state wrong until a person acts, and the harm reaches the house: comfort, energy, safety, devices, alerting, or data automations use. The option covers both a full pool and a reboot: the job runs once, late ([Scheduling and sun times](docs/hubitat-platform-events-state.md#scheduling-and-sun-times)). Put it on every hop of a chain. If a late run would be wrong, keep the default and check the age of the state it guards where that state is next used (a pending request older than its timeout is discarded).\
   *Rule:* `must-run-misfire` · MUST · apps, drivers · review
6. **A watchdog only where the harm is high** (heating, must-stay switches, safety): a cron that compares the wanted state with the actual one and restarts the work, hosted in an existing cron when the app has one. It covers what `misfire` does not: an exception before the re-arm, a bug, an `unschedule()`.\
   *Rule:* `watchdog-where-harm-high` · SHOULD · apps, drivers · review
7. **Guard flags expire.** A flag that blocks new work while earlier work runs (`recoveryActive`, `closing`, a job marked running) stores its start time and counts as cleared once older than the work's longest step, so a lost step cannot block the work for good.\
   *Rule:* `guard-flags-expire` · MUST · apps, drivers · review
8. **Record a new code version only after its re-init has run.** Writing `state.version` (or a driver's stored code version) before the re-init job runs means a lost job is never retried.\
   *Rule:* `version-after-reinit` · MUST · apps, drivers · review
9. **Periodic work may use a `runIn` chain or a cron.** A chain spreads its runs across hubs and restarts on its own; a cron needs a random offset (*Random jitter on recurring schedules*). A chain's re-arm is judged by rules 4 and 5 like any one-shot. Never pass `misfire` to `runEvery*` or `schedule()`: crons survive a full pool and a reboot, and the option is documented for one-shots only ([Scheduling and sun times](docs/hubitat-platform-events-state.md#scheduling-and-sun-times)).\
   *Rule:* `no-misfire-on-cron` · MUST · apps, drivers · lint — Never pass `misfire` to `runEvery*` or `schedule()`

**Judgement calls.**

- **Long but bounded work** (a daily snapshot, a background scan, a reader that walks every app): acceptable when one run at a time is guaranteed, it is infrequent, and a daily run starts at a random minute rather than with the hub's nightly jobs. Prefer splitting it into short steps.\
  *Rule:* `long-work-single-run` · SHOULD · apps, drivers · review — Long work runs one at a time, rarely, at a random minute
- **Many devices on one driver multiply its handler time.** Per-device scheduled jobs are fine while each is short and async. At about 20 devices or more, prefer one poll in the manager app that fans out async calls.\
  *Rule:* `poll-in-manager-at-scale` · SHOULD · drivers · review — At about 20 devices, poll from the manager app, not per device
- **Measure in code that talks to the network.** An integration or polling driver that times its scheduled handlers and logs a warn past its budget shows a held worker that the hub itself does not report.\
  *Rule:* `time-network-handlers` · SHOULD · apps, drivers · review — Network code times its scheduled handlers and warns past its budget

### Hubitat libraries are not real modularity

Moving Groovy code into Hubitat libraries does not provide architectural separation. Library code shares the host's namespace, lifecycle, and sandbox. Treat libraries as include files for code reuse, not as modules with enforced boundaries.

### Shared helpers: copied in, kept in step

This repo uses no Hubitat libraries: every app and driver goes to the hub as one file. A helper several files need lives once in `shared/<block>.groovy` and is copied into each file that uses it; `shared/manifest.json` lists which files take which block, and `scripts/shared_sync.groovy` keeps the copies identical. The copies carry no markers.\
*Rule:* `no-hub-libraries` · MUST · apps, drivers · lint — No Hubitat libraries: every app and driver is one file

- **Before writing a helper, read [`shared/README.md`](shared/README.md).** If a block does the job, add the file to the manifest and run `groovy scripts/shared_sync.groovy sync <file>`: it inserts the functions the file lacks.\
  *Rule:* `use-shared-blocks` · SHOULD · apps, drivers · review — Before writing a helper, check the shared blocks
- **Edit a shared function in `shared/`, never in a copy,** then run `sync` and commit the copies with it. `groovy scripts/shared_sync.groovy --check --all` reports any copy that differs from `shared/`; run it before committing.\
  *Rule:* `shared-blocks-in-step` · MUST · apps, drivers · lint
- A function named like a shared one in a file not listed for that block gets a warning: take the block, or rename the function if it is a different helper.

### Coding conventions

**Static typing.** Use explicit types for return values, parameters, and local variables. Avoid `def`.

```groovy
void refresh() { ... }
String formatLabel(int id, String prefix) { ... }
Map jsonData = parseJson(raw)
```

Two exceptions: Hubitat callback parameters (`evt`, `resp`, `data`) stay untyped per platform convention; genuinely polymorphic values (e.g. `aValue` passed straight to `sendEvent`) stay untyped. Don't use `Object` as a substitute for `def` — it adds no value.\
*Rule:* `explicit-types` · SHOULD · apps, drivers · lint — Explicit types for returns, parameters and locals; no `def`, no `Object`

**Constants and pure computation.** Declare constants with `@Field static final` — a top-level variable without `@Field` reads as `null` inside methods, with no error. ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field)) Use `@CompileStatic` on pure computation methods that don't access Hubitat dynamic properties (`settings`, `state`, `device`, etc.).\
*Rule:* `constants-field-static-final` · MUST · apps, drivers · review — Constants are `@Field static final`\
*Rule:* `compile-static-pure` · SHOULD · apps, drivers · review — `@CompileStatic` on pure computation methods

**Capabilities.** Use current capabilities, not ones the [capability list](https://developer.docs2.hubitat.com/driver/capability-list) marks deprecated. Use `capability "Refresh"` for pollable devices, not `capability "Polling"`.\
*Rule:* `current-capabilities` · SHOULD · drivers · review — Use current capabilities, not deprecated ones

A driver implements every command of each capability it declares, since apps that select the device by that capability call them.\
*Rule:* `capability-commands` · MUST · drivers · lint — A driver implements every command of each capability it declares

**Names the compiler does not check.** Groovy resolves these names at run time, so a misspelled one shows only when its line runs, if at all.

- **A method named in a string exists in the file**: the handler of `runIn`, `runOnce`, `schedule`, `runEvery*`, `subscribe`, `asynchttp*` and `mappings`, and the method behind `page(name: ...)`.\
  *Rule:* `handler-exists` · MUST · apps, drivers · lint
- **A call without a receiver is a method of the file, a hub API or a Groovy method.** The hub's API reference (`/hub/developerDocumentation` on the hub) lists the hub's, apart for apps and drivers: `subscribe()`, for one, is not there in a driver.\
  *Rule:* `known-calls` · MUST · apps, drivers · lint
- **Use the option keys the API reference lists** for `input`, `page`, `section`, `href`, `definition` and the like. A key it does not list gains no behaviour by being there, so a misspelled one is lost in silence.\
  *Rule:* `documented-options` · SHOULD · apps, drivers · lint

**Integer division.** `Long / Long` and `int / int` yield a `BigDecimal`, which breaks overload resolution at runtime (`Math.max(0L, ms / 1000L)` throws `Ambiguous method overloading`). Use `.intdiv()`.\
*Rule:* `intdiv` · MUST · apps, drivers · review — Divide integers with `.intdiv()`

### Error handling

The hub logs an uncaught exception once, at error level, with the line and the method ([Errors in app and driver code](docs/hubitat-platform-sandbox.md#errors-in-app-and-driver-code)). A `catch` is for a failure the code can do something about.

- **Catch at a boundary, and say what failed.** A boundary is where something outside the code can fail: parsing external data, HTTP, a socket, File Manager. The handler logs what failed and on which input, then takes a stated fallback. Elsewhere, let the exception reach the hub's log.\
  *Rule:* `catch-at-boundary` · SHOULD · apps, drivers · review
- **No `try`/`catch` to contain a device command or a child's method.** An exception in a driver command stays in the driver: the calling app runs on, and its `catch` sees nothing. An exception in a child app's method does not reach the parent either; the parent gets `null` ([App endpoints and child apps](docs/hubitat-platform-apps.md#app-endpoints-and-child-apps)). What does throw in the caller is a command the device lacks: check `hasCommand()` before a command only some drivers declare.\
  *Rule:* `no-containment-catch` · MUST · apps, drivers · review
- **No empty `catch`.** One that ignores a failure on purpose says why in a comment.\
  *Rule:* `no-empty-catch` · MUST · apps, drivers · lint
- **Catch `Exception`, not `Throwable`.** `Throwable` includes errors such as `OutOfMemoryError` that code cannot handle.\
  *Rule:* `no-catch-throwable` · SHOULD · apps, drivers · lint
- **A failed read is not an empty file.** Code that reads a file, changes the content and writes it back stops when the read fails. Writing back then replaces the stored history with the one change.\
  *Rule:* `failed-read-not-empty` · MUST · apps, drivers · review

### Lifecycle skeleton

The standard lifecycle methods (`installed`, `updated`, `uninstalled`, `initialize`) are platform-defined; two project conventions matter on top:

- **The lifecycle has a single convergence point.** Both the install path and the preferences-saved path route through it so subscriptions, schedules, and version checks live there exactly once. The convergence method depends on the file shape:\
  *Rule:* `single-convergence-point` · MUST · apps, drivers · review

  | Kind | Install and save converge on | `initialize()` |
  |---|---|---|
  | App | `initialize()` | subscriptions, schedules, version check |
  | LAN, cloud or socket driver | `initialize()` | reconnects, re-arms timers, seeds state |
  | Zigbee or Z-Wave driver with startup work | `initialize()` | clears in-memory flags, re-arms one-shot chains, calls `refresh()`; never `configure()` |
  | Zigbee or Z-Wave driver without startup work | `configure()` | omitted: no empty stub, and none that only calls `configure()` |
  | Matter driver | as the Zigbee row of the same shape | as that row |

  A driver whose only preferences are the logging switches has nothing to apply on Save, so its `updated()` need not reach the convergence point.

  *Driver lifecycle* below has the driver rules.
- **`updated()` resets before reinitializing** — `unsubscribe(); unschedule(); <convergence>` (drivers omit `unsubscribe()`). Same-handler-name `runIn`/`runInMillis`/`runOnce`/`schedule` calls are self-cancelling because the platform's `options.overwrite` defaults to `true` ([Scheduling and sun times](docs/hubitat-platform-events-state.md#scheduling-and-sun-times)) — so a static handler name re-scheduled in the new config does not need `unschedule()` to avoid accumulation. The defensive `unschedule()` matters in narrower cases: handler names that change across configs (e.g., `"check_${index}"` when the index shifts), handlers scheduled from event handlers that the new config no longer fires, and any call site that passes `[overwrite: false]`. Calling `unschedule()` unconditionally remains the convention because it's cheap and protects against all three. It also cancels the one-shot timers that put a value back: an inactive timeout armed by a report, a digital-flag clear armed by a command, a settle after a move. After a bare `unschedule()`, re-arm each such timer whose condition still holds (`if (device.currentValue("acceleration") == "active") runIn(timeout, "accelerationInactive")`), or cancel only the jobs the method owns with `unschedule("name")`. This applies wherever setup runs `unschedule()`, the post-upgrade reconfigure included, since that one fires on the first frame after a code push with no user action.\
  *Rule:* `updated-resets-first` · SHOULD · apps, drivers · review\
  *Rule:* `rearm-after-unschedule` · MUST · apps, drivers · lint — After a bare `unschedule()`, re-arm the timers that put a value back

### Uninstall

The hub deletes an app's child devices and child apps with the app, and runs each one's `uninstalled()` ([Child devices](docs/hubitat-platform-devices.md#child-devices)). `uninstalled()` removes what the hub does not know about:

- the instance's entries in `@Field static` maps, cached secrets included;
- cache and scratch files the code wrote to File Manager;
- sessions, tokens or registrations the code holds at a cloud service.

Data files the user may want afterwards (a history, an export) stay, and the README lists them.\
*Rule:* `uninstall-cleans-own` · SHOULD · apps, drivers · review — `uninstalled()` removes static-map entries, scratch files and cloud registrations

### Version constants and code-push detection

Because pushing source code does not trigger `updated()`, code-aware reconfigure is up to the file itself. The idiom: declare a version constant, and on every entry into a known-reachable lifecycle path, compare it against `state.version` and run any necessary reconfigure.\
*Rule:* `version-constant` · MUST · apps, drivers · review — A version constant, compared with the stored version on a reachable path

```groovy
@Field static final String CODE_VERSION = "1.2.0"

void initialize() {
    if (state.version != CODE_VERSION) {
        log.warn "New version: ${CODE_VERSION} (was: ${state.version})"
        state.version = CODE_VERSION
        // run reconfigure if needed
    }
    ...
}
```

For Zigbee drivers, place the check in `parse()` instead, so the device auto-reconfigures on the first event after a code push (the user doesn't have to re-save preferences). Trigger the reconfigure via `runInMillis` with `misfire: "ignore"` so it doesn't run inline with parsing, and record the version in `configure()`, not in `parse()`: a lost job is then armed again by a later frame (*Shared hub resources*, rule 8). Arm it at most once a minute, so a stream of frames cannot keep pushing it back.\
*Rule:* `version-check-in-parse` · SHOULD · drivers · review — A Zigbee driver checks the version in `parse()` and reconfigures off the parse path

An app's `initialize()` only runs on install or save, so a check there alone sees a push only at the next save. Apps wrap the comparison in a `checkVersion(boolean reinit = true)` helper: every event handler, scheduled handler, endpoint and `appButtonHandler` calls `checkVersion()`, which schedules `runIn(1, "updated", [misfire: "ignore"])`, and `initialize()` calls `checkVersion(false)`, which logs the change with `logVer` and records it. A push then behaves like pressing Done on the first event after it. The version is recorded only once the re-init runs (*Shared hub resources*, rule 8), so a lost job is scheduled again by a later event, at most once a minute. The helper is the `version-check-app` shared block (`shared/README.md`); an app with migration steps on a new version keeps its own. Drivers call the same check from the entry point that runs on its own after a push (`parse()`, a poll, the parent-fed update or socket handler) and re-run their convergence point: `configure()` for radio drivers, `updated()` for socket and cloud drivers (it closes the old connection before `initialize()` opens a new one), nothing for virtual and parent-fed children.\
*Rule:* `version-check-every-entry` · SHOULD · apps, drivers · review — An app calls `checkVersion()` from every entry point

### Version numbers

Versions are `MAJOR.MINOR.PATCH`.

- **PATCH by default**: fixes, layout changes, added rows or fields. MINOR is for a feature users will notice and MAJOR for a change that makes them redo settings or devices; the maintainer decides both.\
  *Rule:* `version-patch-by-default` · SHOULD · apps, drivers · review
- **One bump per release.** Later fixes to a version that has not been released stay under its number and its changelog entry.\
  *Rule:* `version-one-bump` · SHOULD · apps, drivers · review

An app and its UI file bump together (*App and UI version sync*).

### Logging discipline

Every app and driver should expose three boolean preferences and a small set of gated helpers.\
*Rule:* `three-log-prefs` · SHOULD · apps, drivers · review — Three logging preferences: `txtEnable`, `debugEnable`, `traceEnable`

```groovy
input name: "txtEnable",   type: "bool", title: "Enable info logging",            defaultValue: true
input name: "debugEnable", type: "bool", title: "Enable debug logging",           defaultValue: false, submitOnChange: true
if (debugEnable) {
    input name: "traceEnable", type: "bool", title: "Enable trace logging",       defaultValue: false
}
```

Implement the category-based emoji log helpers defined in
[`docs/logging-emoji-scheme.md`](docs/logging-emoji-scheme.md): one emoji per
line encoding the line's *category* (the UI already colors by level), with
`logWarn`/`logError` carrying severity flags and `logTrace` the raw firehose.
Each helper checks the file's existing debug/trace gate and prefixes
`${device.displayName}` (drivers) or `${app.getLabel()}` (apps). Plain
`logInfo`/`logDebug` remain emoji-less for uncategorized lines. `txtEnable` gates
all info-level output (`logInfo` and the info-level category helpers), with an
unset value counting as on; version notices (`logVer`, warn level), warnings and errors always log.\
*Rule:* `log-helper-set` · MUST · apps, drivers · lint — The full set of gated log helpers, used or not

Auto-disable debug and trace after about 30 minutes:

```groovy
if (debugEnable || traceEnable) runIn(1800, "logsOff")
```

The `logsOff` handler clears both flags via `device.updateSetting` / `app.updateSetting` and logs that it did with `logWarn`, so the reason debug output stopped shows whatever the info setting. One-time notices such as settings migrations also use `logWarn`.\
*Rule:* `debug-auto-off` · SHOULD · apps, drivers · review — Debug and trace logging turn themselves off after about 30 minutes

**What each level is for.**

| Level | For | Examples |
|---|---|---|
| error | The code could not do its job, and a person should look | a write that failed after its retries, a rejected login |
| warn | Unexpected but handled; a version change | an unhandled cluster, a value out of range, a failed poll below the outage threshold |
| info | What the device or app did, once per change | switch turned on, setpoint changed, mode entered |
| debug | How it got there | parsed reports, scheduling, HTTP requests |
| trace | Raw data | frames, payloads |

*Rule:* `log-level-fit` · SHOULD · apps, drivers · review — Each log line uses the level its content calls for

### Date handling

Hubitat hub endpoints return ISO 8601 strings with numeric timezone offsets, e.g. `"2026-05-05T23:07:43.088-0400"`. Browsers have not always agreed on parsing an offset without a colon (`-0400`), and an unparseable date fails silently as `Invalid Date`. Current WebKit and V8 both parse it, but older engines are untested. *(unverified for older browsers)*

Always convert timestamps to epoch milliseconds in Groovy before including them in any UI or external API response:\
*Rule:* `epoch-ms-to-ui` · SHOULD · apps · review — Dates go to a UI or API as epoch milliseconds

```groovy
long ts = 0
try { ts = Date.parse("yyyy-MM-dd'T'HH:mm:ss.SSSZ", (String) raw.date).time } catch (Exception ignored) {}
```

In a SPA or other consumer, format with `new Date(ts).toLocaleString()`. Never pass a raw ISO offset date string through to a UI as a display field.

### Units and the temperature scale

- **Temperature code handles the hub's scale.** Code that reads, compares, seeds or writes a temperature uses `location.temperatureScale`: defaults and limits exist for both scales, and a value sent to a device is converted to the device's unit. Code that supports °C only says so in its README and logs a warning on a °F hub.\
  *Rule:* `temperature-scale` · MUST · apps, drivers · review
- **A number that leaves the code carries its unit.** In an API response, an export or a file, each numeric field has its unit in the payload, keyed to the field. A unit in prose or in a comment does not count: a client that reads only the payload has to guess. A timestamp without a year or a zone is the same defect; send epoch milliseconds (*Date handling*).\
  *Rule:* `units-in-payload` · SHOULD · apps · review

### Events

- **`descriptionText` on every event a driver sends**, a sentence a person can read in the device's event list, logged at info level when the value changes.\
  *Rule:* `event-description-text` · SHOULD · drivers · review
- **`unit` on every numeric measurement.**\
  *Rule:* `event-unit` · SHOULD · drivers · review
- **`type` only when the driver can tell.** No protocol says whether a report follows a command or a hand on the device. A driver that sets `type: "digital"` or `"physical"` infers it with the [`digital-type`](shared/digital-type.groovy) shared block; a driver that cannot tell leaves `type` out.\
  *Rule:* `event-type-inferred` · SHOULD · drivers · review

### State and caching discipline

Use persistent `state` only for data that should survive app reloads or is intentionally durable across requests. Use volatile or static in-memory fields when loss on JVM reload is acceptable. Avoid storing in `state` cache data that is readily available from the hub in a single fetch.

Before adding a new cache, define:

- what is cached
- when it expires
- what event clears it
- whether loss on reboot is acceptable

If you cannot explain invalidation in one or two sentences, the cache design is not ready.\
*Rule:* `cache-invalidation-stated` · SHOULD · apps, drivers · review — A cache states what it holds, when it expires and what clears it

### Never store `DeviceWrapper` (or other live platform proxies) in `state`

`state` and `atomicState` are JSON-serialized. Live platform proxies (`DeviceWrapper`, `InstalledAppWrapper`, `location`, the hub, event and subscription objects) work within the method that stored them, but on the next invocation each comes back as a plain `HashMap`, and any method call on it throws. ([`state`, `atomicState` and `@Field`](docs/hubitat-platform-events-state.md#state-atomicstate-and-field))

Store **device IDs** (Hubitat-issued, e.g. `it.id` — string) and rehydrate at read time from the input selection:\
*Rule:* `no-wrappers-in-state` · MUST · apps, drivers · review — Store device ids in `state`, never a `DeviceWrapper` or other live proxy

```groovy
// write
state.includedSensors = wrappers.collect { it.id }

// read
List<DeviceWrapper> live = humiditySensors.findAll { it.id in state.includedSensors }
// or, for a single id
DeviceWrapper d = humiditySensors.find { it.id == storedId }
```

Prefer IDs over labels — labels can be renamed by the user and silently break the lookup.

Citation: Hubitat co-founder bravenel, ["No, you can't put a device in state."](https://community.hubitat.com/t/save-list-of-devices-to-stat-variable/3552) (2018). Vintage but still consistent with current community guidance ([2024 thread](https://community.hubitat.com/t/best-way-to-store-information-settings-about-devices/126036)) and with Hubitat's own example apps (e.g., [`modeSwitches.groovy`](https://github.com/hubitat/HubitatPublic/blob/master/example-apps/modeSwitches.groovy) keys `state.modeSwitch` by `dev.id`, never stores the wrapper).

### Backend owns normalization

When a Groovy app exposes data to a UI, mobile client, or external consumer, normalize raw Hubitat payloads in Groovy whenever practical: stable field names, consumer-friendly maps and lists, computed labels and classifications, firmware-difference handling, dates shaped into safe fields. The consumer should not be the place that learns hub payload quirks.\
*Rule:* `backend-normalizes` · SHOULD · apps · review — Groovy normalizes hub payloads before a UI or client sees them

### Random jitter on recurring schedules

For cloud or external-API polling, randomize the cron offset to avoid synchronized stampedes across hubs and across schedule restarts.\
*Rule:* `jitter-cloud-polls` · SHOULD · apps, drivers · review — Randomize the offset of a recurring cloud poll

```groovy
Random rng = new Random()
String cron = "${rng.nextInt(60)} */${rate} * ? * *"
schedule(cron, "refresh")
```

For sub-minute jitter on `runIn`, use `delay = intervalSecs - 7 + new Random().nextInt(15)`.

### Async HTTP callback contract

The async-HTTP API (`asynchttpGet`/`Put`/`Post`) is platform-standard. The project convention is that every callback runs three checks in order before reading the response body:

1. `resp.hasError()` — log and return.
2. `resp.getStatus() == 200` (or `207` if applicable) — log and return otherwise.
3. Then read `resp.data`/`resp.json`/etc., with a `try`/`catch` around any JSON parsing.\
   *Rule:* `async-callback-three-checks` · MUST · apps, drivers · review — An async callback checks `hasError()`, then the status, then reads the body

Pass per-request context (URL, retry count, identifying ID) through the `extraData` argument; it arrives as `data` on the callback.

### When sync HTTP is the right call

The async-HTTP contract above is the project default. It is the right tool for **background work** — scheduled polls, event-handler reactions, fan-out queries across many devices — where the caller has nothing to wait on, the workload may run concurrent with other async work, and the platform's 8-call async pool per app needs headroom.

Two cases legitimately call for sync HTTP. Both are present in this repo.

**1. Inside `dynamicPage` rendering.** Hubitat `dynamicPage` builds and returns the page Map in a single synchronous method call; there is no platform mechanism to suspend rendering and await an async callback mid-render. Any data the page needs from hub APIs has to be in hand by return time. The async escape hatch — "kick off the call, render placeholders, force a page reload when the result lands" — replaces a short blocking call with a multi-reload state machine that the user can interrupt by clicking away. It is worse, not better. Compounding the constraint: pages that iterate (one call per app/device) can issue dozens of HTTP calls per render, far past the per-app pool of 8 concurrent async calls; the excess would queue behind it and land after the page has already rendered.

Canonical example — `apps/utilities/DeviceSwapHelper.groovy`, `previewPage()`. Its scan loops over the apps using a device with sync `httpGet` calls to `statusJson` and `listJson`, and `discoverPageGraph()` renders configuration pages until it has found each input, up to 8 per app, skipping wizard apps such as Rule Machine whose inputs sit on pages it can't open. Each page is a full render: before that cap and skip, a 17-app preview took 13 s, almost all of it in 67 page renders; after, 2 to 3 s.

When even that is several seconds (a device used by dozens of apps on a C-7), the page shouldn't sit blank. The same app moves the whole sync scan into one scheduled job, `backgroundScan()`: the first render starts it with `runInMillis` and returns "Scan in progress, please wait…" with `dynamicPage(refreshInterval: 2)`; the job stores its result in `state`, and the next refresh renders it. Every later render (a checkbox click, a return from the confirm page) reuses the stored scan until Refresh Scan, a swap or the main page clears it. This is not the async escape hatch above: the work is still sync calls in one execution, there are no per-call callbacks, and with `singleThreaded: true` a refresh that arrives mid-scan simply waits for it.

**2. Driver commands that return a value to their caller.** Hubitat invokes driver commands synchronously: `setHeatingSetpoint`, `setMode`, `refresh`. If the command's body calls an external API and acts on the result — fire a device event reflecting the new state, retry on auth failure, decide whether the operation actually succeeded — the simplest correct implementation is a sync HTTP call inside the command. Restructuring around async means continuation chains: token-check callback → token-refresh callback → API-call callback → event-emit, with intermediate state stashed in `state.*` between hops. The sync form has 5 lines and obvious semantics; the async form is a 30-line state machine with new failure modes (callback never fires, state from a previous command bleeds into the next, retries race the timeout). Latency on a user-initiated thermostat command is invisible. The command runs on its caller's thread: from an app's scheduled or event handler it holds a shared worker for its full worst case, retries included, so keep its `timeout` short (see *Shared hub resources*).

Canonical example — `drivers/EcobeeCompanion.groovy`. `callEcobeeApi(method, path, ...)` returns a `Map` synchronously to every command path and retries once on HTTP 401; `refreshToken()` and `checkAndRefreshToken()` return a `Boolean` that callers check before issuing API calls. The OAuth bootstrap calls in `connect()` and `authorize()` could migrate to async without any of these concerns, but they're one-shot user-triggered calls run twice in the device's lifetime — migrating only the cheapest sites would leave the file inconsistent without making it better.

**The contract, confirmed.** Async is right when the work is background, fan-out, or event-handler-shaped — the caller doesn't need a return value, latency is invisible to a user, and many calls may be in flight at once. Sync is right when the work is on the synchronous critical path of a user-facing operation and the caller structurally depends on the return value — page render, command dispatch, a dependent chain that completes inside one logical user action. The two files above are not violations of the async-HTTP contract; they are the shapes the contract carves out.\
*Rule:* `async-by-default` · SHOULD · apps, drivers · review — Async HTTP for background work; sync only in a page render or a command that returns a result

### Fail-soft defaults

For monitoring, diagnostics, and dashboard-style apps, partial data is usually better than a hard endpoint failure. Prefer returning incomplete-but-usable payloads over brittle strictness:

- map-shaped failures should degrade to `null` or `{}`
- list-shaped failures should degrade to `[]`
- text-fetch failures should degrade to `null`

This default does not apply to writes or destructive actions, which should fail loudly.\
*Rule:* `fail-soft-reads` · SHOULD · apps · review — Monitoring and dashboard reads degrade to partial data\
*Rule:* `writes-fail-loudly` · MUST · apps, drivers · review — Writes and destructive actions fail loudly

### Cloud and LAN polling

An answer to a poll shows that the service is reachable. It does not show that the device reported: a service repeats the last values it holds, for a dead device as for a quiet one. Two errors follow. Sending every answer makes a dead device look active. Sending only changed values makes a healthy device in a stable room look silent. A driver fed by a poll follows these rules:

- **Send a sample when the service shows that the device reported it.** Most services stamp a sample or a property with a time that the device moves: a sample time, a last-report time, a per-property update time. Keep the last one seen, in memory or in `state`. When it has advanced, the answer is a device report: send its values with plain `sendEvent`, changed or not, as for any device report. When it has not, the answer is a repeat: send only a value that differs from the current one (`sendChanged`), since a setting written from an app or from the hub changes the answer without a report from the device. `device.lastActivity` then means that the device last reported or changed, as it does for a radio device.\
  *Rule:* `poll-send-on-device-report` · MUST · drivers · review
- **Check what moves that time before relying on it.** It has to advance when the device re-posts an unchanged value, and it must not advance on a read or on a write from the hub. What was found for each service is in [the device reference](docs/hubitat-device-reference.md) (Ayla, Ecobee, Awair, Airthings, Blink).\
  *Rule:* `poll-check-report-time` · SHOULD · drivers · review
- **Where the service gives no such time, send a value only when it changed**, with `sendChanged` from the `send-changed` shared block. `device.lastActivity` then means the last change, and a healthy device can stay quiet for hours (Blink cameras). Declare every such attribute in the metadata: an undeclared one has no current value and is sent on every poll.\
  *Rule:* `poll-send-changed` · MUST · drivers · review
- Send `healthStatus` on change, from the service's own evidence (`updateHealth` in the same block, and the outage rules below).\
  *Rule:* `health-status-on-change` · SHOULD · drivers · review
- Don't keep the time of the last poll in an attribute: it changes on every poll, so it is stored every time. Keep it in memory or in `state` when code needs it. A time the service gives for its own data, such as a sample time, changes only with new data and is fine as an attribute.\
  *Rule:* `no-poll-time-attribute` · SHOULD · drivers · review
- Identity that does not change between polls (firmware version, serial number) goes in data values (see [`device.updateDataValue` for device metadata](#deviceupdatedatavalue-for-device-metadata)).\
  *Rule:* `identity-in-data-values` · SHOULD · drivers · review
- The poll interval is the user's setting. Offer the choices the service allows and don't override the pick.\
  *Rule:* `poll-interval-user-setting` · SHOULD · apps, drivers · review
- Log a change, not a poll: no info line on every poll.\
  *Rule:* `no-log-per-poll` · SHOULD · apps, drivers · review

Reference implementations: VisiblAirManager skips a sensor whose sample time has not moved (`dispatchSensorData`); the Blink drivers send on change. Hubitat staff on comparing before sending: the current value is cached, so the check is cheap ([mike.maxwell](https://community.hubitat.com/t/best-way-to-decide-when-to-fire-events-compare-currentvalue-or-not/30822)).

### Cloud API outages

An integration that logs an error on every failed poll pages the user once per poll for the whole outage, because Log Monitor forwards errors to a notifier. The rules cover a poller whose outage stops what the app or driver does; a fetch whose failure leaves the code working from other inputs (a daily forecast behind a sensor) logs a warn and is not covered. Cloud pollers follow these rules:

- Count consecutive failed polls as one streak, whichever step failed (login, fetch, parse). Commands the user runs still log an error on each failure.\
  *Rule:* `outage-one-streak` · SHOULD · apps, drivers · review
- Below a small threshold of polls, log each failure at warn, since these services should not fail. At the threshold, log one error, then a warn every hour while the outage lasts, and one info line on recovery with the outage length. Log Monitor pages on errors only, so an outage pages once.\
  *Rule:* `outage-log-ladder` · MUST · apps, drivers · review
- Keep polling at the normal rate. Honor `Retry-After` when the server sends one, with a ceiling so a bad header can't stop polling for good.\
  *Rule:* `outage-keep-polling` · SHOULD · apps, drivers · review
- Report health on each child's `healthStatus` attribute (`online`/`offline`). No capability defines it, so drivers declare it as a custom attribute. A child also goes offline when its own data stops while the API is up, and the event's `descriptionText` gives the reason. The `online` event that ends an outage carries the recovery line ("back after 6 h 5 min, 73 polls failed").\
  *Rule:* `outage-health-status` · SHOULD · apps, drivers · review

Reference implementations: VisiblAirManager (`pollFailed()`/`pollSucceeded()`, threshold 3) and FGLairManager (threshold 5, `noteRetryAfter()`). Home Assistant's [`log-when-unavailable`](https://developers.home-assistant.io/docs/core/integration-quality-scale/rules/log-when-unavailable/) rule takes the same approach.

**A rejected login is not an outage.** When the service refuses the credentials themselves (not a timeout, not a 5xx), stop polling, mark the children offline, log one error and say on the app page what to enter again. Polling resumes when the user saves new credentials. Retrying a refused login at the poll rate can lock the account.\
*Rule:* `credential-failure-stops` · MUST · apps, drivers · review

### Secrets: storage and display

Anyone with admin access to a hub can read app settings, `state`, device preferences and data values, attributes, events and logs, and these also end up in screenshots, forum posts and diagnostics. A secret must not be readable in any of them. It must still be identifiable enough to troubleshoot.

**What is a secret.** A value that grants access on its own or with public information: a password or PIN, an access, refresh, session or bearer token, an API key or secret, a signing or private key, a cookie, or a webhook URL whose path is the credential. Identifiers are not secrets and stay readable everywhere: IP and MAC addresses, hostnames, device, app, hub and account ids, client ids, serial numbers and usernames. Masking an identifier only makes troubleshooting harder.\
*Rule:* `identifiers-readable` · SHOULD · apps, drivers · review — Identifiers are not secrets and stay readable

**Storage.**
- A secret the user types is read once, stored with `encrypt()` in `state`, and its setting removed (`app.removeSetting()` / `device.removeSetting()`). A token received from a service is stored only encrypted.\
  *Rule:* `secret-encrypted-at-rest` · MUST · apps, drivers · review — A secret is stored encrypted and its setting removed
- Encryption is on by default, and the user can turn it off with an `encryptSecrets` setting ("Store … encrypted"). The hub's key stays with the hub, so a backup restored onto other hardware can't decrypt anything: a login, password, pairing or token has to be entered or made again. With the setting off, a typed secret goes back into its setting and a token into plain `state`, and they survive the move; turning it back on encrypts them again. The help text recommends leaving it on and entering the secrets again on the new hub, since a backup made with it off holds them in plain text, and gives the turn-off steps as the alternative. A driver's also says that a driver switch erases the encrypted secrets. Any app or driver that stores a secret offers the setting. The built-in lock drivers' "Encrypt lock codes" preference is the same trade, and Hubitat's [Lock Code Manager docs](https://docs2.hubitat.com/en/apps/lock-code-manager) note that encrypted codes don't survive a migration.\
  *Rule:* `secret-encrypt-setting` · MUST · apps, drivers · review — Encryption is on by default, with an `encryptSecrets` opt-out
- `shared/secret-store-app.groovy` and `shared/secret-store-driver.groovy` hold the setting, the reads and writes, the cache below and the handling of a ciphertext that can't be decrypted: it is kept, counts as not stored, and is tried again after a reboot or code save. The caller doesn't erase anything else on a failed read, nor send a request without the secret. Use them.\
  *Rule:* `secret-store-block` · SHOULD · apps, drivers · review — Use the secret-store shared blocks
- `decrypt()` is slow ([Sandbox and Groovy](docs/hubitat-platform-sandbox.md#sandbox-and-groovy)), so the plaintext is cached in a `@Field static ConcurrentHashMap` keyed by app or device id, holding `[ciphertext, plaintext]` so a rewritten value misses. Drop the entry when the value is cleared and in `uninstalled()`.\
  *Rule:* `secret-cache` · SHOULD · apps, drivers · review — Cache decrypted plaintext in memory; drop it on clear and uninstall
- With encryption on, plaintext never goes into `state`, settings, data values, attributes, events, logs or scheduled-job data. With it off, it goes only to the setting or `state` key the secret is stored in.\
  *Rule:* `secret-no-plaintext-elsewhere` · MUST · apps, drivers · review
- Values stored in plain text by an earlier version are encrypted on upgrade, unless the setting is off.\
  *Rule:* `secret-migrate-on-upgrade` · MUST · apps, drivers · review
- Keep secret and non-secret parts apart. In a URL only the secret parts are secret: the password in `user:pass@`, and the value of a query parameter named like a credential (`access_token`, `apiKey`, `X-Amz-Signature`, ...). Host, path and other parameters stay readable.\
  *Rule:* `secret-parts-apart` · SHOULD · apps, drivers · review

**Display.** Show a stored secret the way WordPress shows an API key ([`_wp_connectors_mask_api_key()`](https://developer.wordpress.org/reference/functions/_wp_connectors_mask_api_key/)):
- **Tokens and API keys** (long random values): bullets, then the last 4 characters, e.g. `access_token=••••••••a1b2`. The 4 characters let you match the value against the issuing side (Maker API's token list, an app's endpoint URL). That matters because an app can hold several OAuth tokens since 2.5.2 and the app id no longer tells them apart. Hubitat's tokens are UUIDs, and 4 hex characters give away 16 of their 122 random bits. One exception: an app's own page may show its endpoint URL with the full token so the admin can copy it, since that page sits behind the hub's admin UI.\
  *Rule:* `secret-mask-last-four` · MUST · apps, drivers · review — Show a token or API key as bullets and its last 4 characters
- **Passwords and PINs**: bullets only, `••••••••`. The end of a password is a real leak.\
  *Rule:* `secret-mask-password` · MUST · apps, drivers · review — Show a password or PIN as bullets only
- Logs and events show the same masked form, so a rejected token in the logs can be matched too. Error messages name the secret that failed ("HTTP 401: the stored access_token was rejected; enter the current one").\
  *Rule:* `secret-masked-in-logs` · MUST · apps, drivers · review — Logs and events show secrets in the same masked form
- A field that shows a stored secret keeps it when saved unchanged, and a new value replaces it, as Node-RED does with its password placeholder ([credentials](https://nodered.org/docs/creating-nodes/credentials)). A titled input says so: "Password (stored, enter only to change it)".\
  *Rule:* `secret-field-keeps-value` · SHOULD · apps, drivers · review — A field showing a stored secret keeps it when saved unchanged
- No command or button reveals a stored secret: an admin could press it.\
  *Rule:* `secret-no-reveal` · MUST · apps, drivers · review

Prior art: Node-RED keeps stored passwords out of the editor and shows a placeholder; Vercel makes secret variables "write-only after saving" and leaves config readable ([docs](https://vercel.com/docs/environment-variables/sensitive-environment-variables)); `kubectl describe secret` shows sizes instead of values ([docs](https://kubernetes.io/docs/tasks/configmap-secret/managing-secret-using-kubectl/)); OpenTelemetry keeps a URL's query keys and replaces only sensitive values ([url attributes](https://opentelemetry.io/docs/specs/semconv/registry/attributes/url/)).

### Files, names and metadata

- **An app lives in its own folder**, `apps/<Name>/`, with a `README.md` and its `tests/`.\
  *Rule:* `app-folder` · SHOULD · apps · review
- **An integration** (a parent app with child drivers for one vendor) lives in `integrations/<Vendor>/`: `<Vendor>Manager.groovy` with the app name "<Vendor> Manager", one `<Vendor><Type>.groovy` per child driver type, and a `README.md`. "Manager" is kept for these parents. A driver for a single device stays in `drivers/`.\
  *Rule:* `integration-naming` · SHOULD · apps, drivers · review
- **`definition()` carries** the `iamtrep` namespace, an `importUrl` to the file's raw URL, and for an app whose folder has a README, a `documentationLink` to that folder (`https://github.com/iamtrep/hubitat/tree/main/apps/<Folder>`). The hub shows it as the help icon on the app page.\
  *Rule:* `definition-metadata` · SHOULD · apps, drivers · lint
- **Every source file starts with a copyright line and an `SPDX-License-Identifier`.** A file derived from someone else's work keeps their copyright line and licence identifier.\
  *Rule:* `spdx-header` · MUST · apps, drivers · lint

### README content

A README for an app, a driver or an integration covers, in this order where they apply: what it does and what it connects to; what it needs (devices, accounts, firmware); installation and setup; the settings whose meaning is not obvious; how and how often its data updates; known limits; removal, and what stays behind; troubleshooting.\
*Rule:* `readme-content` · SHOULD · apps, drivers · review

### Firmware-dependent platform APIs

The oldest supported firmware is 2.5.0. Code must run on it, or check the firmware and fall back as below. HTTP replies differ between 2.5.0 and later builds (HttpClient 4 before 2.5.1, HttpClient 5 from 2.5.1); the [HTTP subsystem](docs/hubitat-platform-http-lan.md#http-subsystem) notes say which idioms work on both.\
*Rule:* `min-firmware` · MUST · apps, drivers · review — Code runs on firmware 2.5.0 or checks and falls back

A platform method whose signature changed between firmware releases throws on a hub that runs the older one. Compare `location.hub.firmwareVersionString` against the first release that has the signature, store the result, and branch on it. Compare the version components as integers, since string comparison puts `2.4.10` before `2.4.9`. Reference: IPReachabilitySensor's `supportsPingTimeout()`, which picks `NetworkUtils.ping(ip, count, timeout)` when the firmware supports it and `NetworkUtils.ping(ip, count)` otherwise.\
*Rule:* `firmware-signature-check` · MUST · apps, drivers · review — Check the firmware before calling a method signature older firmware lacks

## Apps

### App lifecycle and subscriptions

Apps follow the common lifecycle skeleton. When post-reboot recovery matters (re-evaluating switch state, re-establishing connections, refreshing devices), subscribe to the system start event:

```groovy
subscribe(location, "systemStart", "systemStartHandler")
```

The handler typically refreshes devices and re-evaluates the app's monitored conditions.\
*Rule:* `subscribe-system-start` · SHOULD · apps · review — Subscribe to `systemStart` when recovery after a reboot matters

**What a reboot does to scheduled work.** `runIn` and `schedule` jobs are stored in the hub database and survive a reboot. A one-shot that fell due **while the hub was down** is dropped, unless it passed `misfire: "ignore"`: then it runs once, early in uptime. `systemStart` arrives minutes into uptime, after the first scheduled jobs have run ([Scheduling and sun times](docs/hubitat-platform-events-state.md#scheduling-and-sun-times), [Reboot and firmware update](docs/hubitat-platform-events-state.md#reboot-and-firmware-update)). What a reboot also breaks is everything outside the job table:

- A handler interrupted mid-run loses its `state` writes (state commits at method exit). A chain that re-arms with `runIn` at the end of its handler dies there.
- In-memory data is gone: `@Field static` values, open sockets, pending async HTTP callbacks.
- Persisted flags now describe the world before the reboot (a stored "connected" mode, an "in progress" marker) and can stop an app from reconnecting or polling.
- Overdue jobs fire while radios and integrations may still be starting.

So handlers must tolerate running early in startup, before `systemStart`, and the `systemStart` handler is the place to clear flags about in-memory or connection state and re-arm chains whose one-shots lack `misfire: "ignore"`. The same loss happens without a reboot when every scheduled worker stays busy (see *Shared hub resources*), and then no `systemStart` follows; a must-run one-shot passes `misfire: "ignore"` for both cases (rule 5 there). Community reports that "runIn schedules don't survive a restart" fit the dropped overdue one-shot as well as the stale-flag and interrupted-handler cases. The self-healing pattern below covers all of them.\
*Rule:* `tolerate-early-start` · MUST · apps, drivers · review — Handlers tolerate running before `systemStart`; its handler clears stale flags and re-arms chains

**Self-healing transient states.** A time-delayed state transition must never
depend solely on a single scheduled callback. Persist the transition's start
timestamp; on *every* evaluation of a transient state — and on `initialize()` —
re-derive due-ness from the timestamp and either complete or re-arm. A callback
lost to a crash mid-handler, a missed schedule, or a code push then self-heals on
the next event instead of stranding the app. Reference: HFC
`servicePendingTransition()`. Contrast with SensorAggregatorDiscreteChild's
stale-sequence approach (let orphan timers no-op and re-derive), which suits apps
where the transition is cheap to recompute from scratch. The sequence must only
count up: a reinit that restarts it at 1 lets a new event reuse a pending orphan's
number, and the orphan then commits early *(observed 2.5.2.134 before
SensorAggregatorDiscreteChild 0.3.6)*.\
*Rule:* `self-healing-transitions` · MUST · apps · review — A timed transition never depends on one scheduled callback

### Safety actions

A safety action is one whose loss risks damage: a pump shutoff, a heater turned off, a valve closed, a fan stopped on a smoke or CO alarm. An action whose loss costs energy or comfort only is not one: an interlock that blocks heating while a window is open, a schedule that pauses a zone. See also *Concurrency* (a safety action behind a `singleThreaded` queue) and *Self-healing transient states* above.

- **The safety write comes first**, before notifications, status outputs and anything else that can throw or take time.\
  *Rule:* `safety-write-first` · MUST · apps · review
- **Verify and re-send.** After the write, check the device's reported value on a timer and send again until it matches. The state and the timers that mark the emergency stay until it does.\
  *Rule:* `safety-verify-resend` · MUST · apps · review
- **After a restart or a re-init, decide from the device.** Whether the pump is running comes from the device's current value and a stored start time, with the same threshold the event handler uses, not from a stored flag alone.\
  *Rule:* `safety-rederive-from-device` · SHOULD · apps · review

### OAuth-served HTTP endpoints

App-served UIs and programmatic APIs use Hubitat's per-app OAuth path (`oauth: true` + `mappings { }` + `createAccessToken()`). The architectural property that matters: endpoints reachable via `${getFullLocalApiServerUrl()}/...?access_token=${state.accessToken}` work without an active hub admin session — that is what makes app-served UIs viable for users.

An app can enable OAuth for itself on install, so nobody has to toggle it in the code editor: catch the `createAccessToken()` failure, enable OAuth through the hub's loopback API, and retry. HubInspector's `autoEnableOAuth()` / `checkOAuth()` is the reference implementation.\
*Rule:* `oauth-self-enable` · SHOULD · apps · review

### Cross-origin (CORS) and multi-hub browser clients

The local OAuth API sends no CORS headers ([OAuth endpoint](docs/hubitat-internal-apis-apps.md#app-oauth-endpoint-authentication-bearer-header)), so a browser page served by one hub cannot read another hub's API response directly. Browser-based multi-hub tools therefore cannot fan out to peer hubs from the client: the cross-hub calls must run server-side on the hub that serves the page, which forwards them and returns the result same-origin.

Such a forwarding route is **not** the "pure passthrough" forbidden under API endpoint design below — that rule assumes the consumer can fetch the target directly under an admin session, which the CORS boundary makes impossible. Keep the forwarder hardened: whitelist the forwarded operations and address peers by a stable id, never by a caller-supplied URL or token.\
*Rule:* `forwarder-hardened` · MUST · apps · review — A cross-hub forwarder whitelists operations and addresses peers by a stable id

*(The cloud relay places every hub under one `cloud.hubitat.com` host, which would make browser-direct calls same-origin — at the cost of routing LAN traffic through Hubitat's cloud.)*

### API endpoint design

Apps that expose `/api/*` routes should classify each route into one of three categories:

- **App-owned** — exposes app state, performs a write, runs orchestration, or composes data only the app can produce. Always justified.
- **Aggregator** — fetches multiple hub resources, normalizes them, and serves a consumer-specific contract. Justified by aggregation, normalization, or shared-cache and fail-soft behavior the consumer should not duplicate.
- **Pure passthrough** — a thin wrapper over a single hub endpoint with no aggregation, normalization, or app state. **This category should be empty.** A passthrough route earns no architectural benefit; the consumer can fetch the hub directly under an admin session.

If a new route would be a pure passthrough, do not add it. Fold it into an aggregator, add real normalization, or leave the data for the consumer to fetch directly.\
*Rule:* `no-passthrough-routes` · SHOULD · apps · review

### Endpoints and browser UIs

An OAuth route is reachable by anyone who holds the token, and a browser UI renders names that come from devices and apps.

- **A read is a `GET`; a change is a `POST`, `PUT` or `DELETE`.** A `GET` never changes state.\
  *Rule:* `endpoint-method-per-route` · SHOULD · apps · review
- **Validate every parameter** against what the route allows: type, range, or a list the app owns. A file name from a client is matched against a fixed pattern or the app's own list before it reaches File Manager.\
  *Rule:* `endpoint-validate-input` · MUST · apps · review
- **Address a list item by a key, not by its position.** A position names a different item once the list changes between the page load and the request.\
  *Rule:* `list-items-by-key` · MUST · apps · review
- **The client gets a status code and a short message.** Stack traces, paths and upstream responses go to the log.\
  *Rule:* `endpoint-generic-errors` · SHOULD · apps · review
- **Escape for where the text goes.** Put text in the page with `textContent`. Code that builds HTML strings escapes `&`, `<`, `>`, `"` and `'`, in attribute values too.\
  *Rule:* `html-escape-by-context` · MUST · apps · review
- **The access token is a secret** (*Secrets*): not in logs, events, exports or saved reports.\
  *Rule:* `token-is-secret` · MUST · apps · review

### App and UI version sync

When a Groovy app is paired with a UI artifact (single-page app, dashboard tile, file-manager HTML), the two are version-coupled by design. Any change that alters the API/UI contract or UI behavior must bump **both** `CODE_VERSION` constants — the Groovy one and the HTML one — in lockstep.\
*Rule:* `app-ui-version-lockstep` · MUST · apps · review — An app and its UI file bump their versions together

### Settings migration

Hub settings persist across code pushes — left-behind settings don't disappear on their own. When changing a settings schema:

1. Detect the prior schema by setting presence (e.g. `if (settings.oldField != null)`).
2. Write the new shape with `app.updateSetting(name, [type:..., value:...])`.
3. Remove the old shape with `app.removeSetting(name)`.
4. Clean obsolete state via `state.remove(...)`.

Run migration once, idempotently, at the top of `initialize()`.\
*Rule:* `settings-migration` · SHOULD · apps · review — Migrate settings once, idempotently, at the top of `initialize()`

The platform doesn't support nested-Map settings, so multi-instance apps typically encode per-instance fields with prefixed names (e.g. `group${N}.fieldName`) and access them via small accessor helpers.

### Parent/child patterns

The mechanics of nested apps (`app(...)` declaration, `parent: "ns:Name"`) and child devices (`addChildDevice`, `getChildDevices`, `deleteChildDevice`) are platform-standard. The project conventions on top:

- **DNI prefix scheme.** Every parent uses a stable DNI prefix (e.g. `visiblair-${uuid}`) so children are identifiable at a glance and won't collide with hand-created devices.\
  *Rule:* `dni-prefix` · SHOULD · apps · review — Every parent uses a stable DNI prefix
- **Push from parent, callback from child.** Parents push data via custom child methods (`child.updateSensorData(map)`); children call back via custom parent methods (`parent.refreshSensor(dni)`, `parent.sendFirmwareCommand(uuid, cmd)`). Avoid raw `state` sharing across the boundary.\
  *Rule:* `parent-child-methods` · SHOULD · apps, drivers · review — Parents push through child methods; children call back through parent methods
- **The app does the work, a child device is the handle.** Automation that selects, watches or commands other devices is an app: drivers can't select devices, `subscribe()`, read hub variables or serve `mappings` ([What only an app can do](docs/hubitat-platform-apps.md#what-only-an-app-can-do)). When rules, Maker API, dashboards, MCP or voice assistants need to drive or watch one instance, give it a child device whose commands call the parent and whose attributes report its status. The device addresses that one instance and holds no logic. Reference: HVAC Scheduler, one device per program, which fixes the built-in scheduler's ambiguous by-thermostat targeting.\
  *Rule:* `child-device-handle` · SHOULD · apps · review
- **Orphan tracking, explicit user action.** When the parent's source-of-truth changes (a sensor unenrolls upstream, etc.), diff the active DNI `Set` against `getChildDevices()` and surface orphans for the user to remove explicitly. Don't auto-delete child devices — they may carry user-edited labels, dashboard pins, or rule references.\
  *Rule:* `no-auto-delete-children` · MUST · apps · review — Orphaned child devices are shown for the user to remove, never auto-deleted

### App outputs and inputs

- **An output the app owns is a child device.** When a switch or sensor exists only as the app's output, the app creates it as a component child (`isComponent: true`) in `initialize()`, idempotently. A capability input is for a device the user already has. A pre-created device bound through an input can be left unpicked, and stays behind when the app is removed.\
  *Rule:* `owned-outputs-children` · SHOULD · apps · review
- **A status is a contact sensor; a switch is for something that can be actuated.** A status other automations read (data stale, service unreachable, outage in progress) is a contact sensor.\
  *Rule:* `status-output-contact` · SHOULD · apps · review
- **An app publishes an attribute only with a named consumer**: a rule or app that subscribes, a dashboard tile, or an external reader. Counters and bookkeeping go in `state` and on the app's page. Every event counts against the app's event queue ([Event queue and excessive-load limits](docs/hubitat-platform-events-state.md#event-queue-and-excessive-load-limits)).\
  *Rule:* `attribute-needs-consumer` · SHOULD · apps · review
- **The actuator is the source of truth.** An app that drives a device reads the device's current value at the top of each evaluation and corrects its own record first. A record kept only in `state` goes wrong when someone operates the device by other means.\
  *Rule:* `actuator-source-of-truth` · SHOULD · apps · review
- **Pause inputs come as a pair**: two multi-select switch inputs, `pauseWhenOn` ("Pause while any of these is on") and `pauseWhenOff` ("Pause while any of these is off"). A single switch cannot pause for two reasons at once.\
  *Rule:* `pause-inputs-pair` · SHOULD · apps · review
- **No setting until someone asks to tune it.** A number is a constant with a documented default; the README explains it and the page links there. A setting costs a page element, validation and a migration.\
  *Rule:* `no-speculative-settings` · SHOULD · apps, drivers · review
- **Don't refuse a deliberate settings change.** Save it and log what it means. Refuse only a configuration that cannot work at all.\
  *Rule:* `allow-deliberate-settings` · SHOULD · apps · review

### App pages

Page options are in [App page rendering](docs/hubitat-platform-apps.md#app-page-rendering-dynamicpage).

- **A destructive button asks first.** It is an `href` to a confirmation page that lists what will be removed, hides Done and carries a single-use token in the confirm link's `params`.\
  *Rule:* `confirm-destructive-buttons` · SHOULD · apps · review
- **A confirmation page has two exits**: confirm and cancel. Hide the page's default button.\
  *Rule:* `confirmation-two-exits` · SHOULD · apps · review
- **Status colours use the page's own classes** (PrimeFlex), not inline `color:` styles.\
  *Rule:* `status-colour-classes` · SHOULD · apps · review
- **Page text is in English.** An app made for Quebec residents (Hilo) offers French and English. Logs are in English in every app.\
  *Rule:* `ui-language` · SHOULD · apps, drivers · review
- **Secrets are masked by default; names and addresses are hidden only on request.** An app that stores or shows log or event text masks secrets unless the user turns that off, and hides private details only when the user turns that on.\
  *Rule:* `masking-defaults` · MUST · apps · review

### Choosing `singleInstance`

Set `singleInstance: true` when a second instance would duplicate work or split what belongs together:

- **Integration roots** bound to one account or a fixed DNI prefix. A second instance polls the account twice and creates child devices whose DNIs collide, so `addChildDevice` throws. Examples: VisiblAirManager, FGLairManager, BlinkManager.
- **Apps that watch or serve the whole hub.** A second instance subscribes twice and sends duplicate notifications or runs duplicate scans. Examples: HubInspector, StartupShutdownMonitor, LocationEventMapper.
- **Parents that exist to create child apps**, where the parent's page is how the user adds a new child. The admin interface lists child apps nested under their parent, so one parent keeps every child in one group behind one "add" button, and a second parent splits them into two groups. Examples: AttributeLogger, SensorAggregator, HvacScheduler.

Leave it off when each instance is one independent use (HumidityFanController, SwitchMonitor, MirrorSwitch), including apps that only own a child device as their output handle (HvacSeasonManager, IndoorAirQualityController).\
*Rule:* `single-instance-fit` · SHOULD · apps · review — `singleInstance: true` when a second instance would duplicate work or split a group

## Drivers

### Driver design principles

- **A driver translates.** It turns device messages into attributes, and commands and preferences into device messages. Schedules, rules and history belong to apps.\
  *Rule:* `driver-translates` · SHOULD · drivers · review
- **Leave derived values to apps.** If an app can compute a value from the driver's attributes (daily totals, cost, averages), the driver doesn't. A conversion an attribute needs, such as units or battery voltage to percent, belongs in the driver.\
  *Rule:* `no-derived-values` · SHOULD · drivers · review
- **Report what the device reports.** Don't correct or complete a reading. When a meter restarts, `energy` restarts, and whoever uses the history handles the drop.\
  *Rule:* `report-as-reported` · SHOULD · drivers · review
- **Use the device's own function when it has one.** Don't rebuild it in the driver.\
  *Rule:* `use-device-function` · SHOULD · drivers · review
- **`state` is expendable, and attributes aren't storage.** A driver switch clears `state`. ([Driver switch](docs/hubitat-platform-devices.md#driver-switch)) Keep there only what `configure()`, `refresh()` or the next messages rebuild, and keep no running totals in either. Metadata goes in data values, the user's choices in preferences.\
  *Rule:* `driver-state-expendable` · MUST · drivers · review — A driver's `state` holds only what the device or `configure()` rebuilds
  - Exception: pairing keys and tokens may live in `state`, encrypted as the *Secrets* section describes. The device or account is then paired again after a driver switch; the driver's README says so.
- **Use a capability only for its documented or widely accepted purpose.** Apps offer devices by capability, so a wrong one puts the device in the wrong lists. A thermostat's keypad lock is a custom attribute and command, not `Lock`. A value sent to the device is a preference or a custom command, not `Notification`.\
  *Rule:* `capability-documented-use` · MUST · drivers · review
- **Prefer the simpler driver.** Add a preference, attribute or command when someone needs it.\
  *Rule:* `simpler-driver` · SHOULD · drivers · review

### Reports and variants

- **A device that reports too often gets its reporting changed, not a filter in `parse()`.** Expose the reporting interval and change as preferences and apply them in `configure()`. The one guard before `sendEvent` is a sentinel value the protocol defines as "no reading" (`0xFFFF` for an unsigned 16-bit value, `0x8000` for a signed one). Presence updates and the removal of a digital-command record run before any such guard, on every report. A filter that a device's firmware forces, because it ignores its reporting configuration, carries an `arch:ok send-every-device-report` marker naming the model.\
  *Rule:* `fix-chatter-at-device` · SHOULD · drivers · review
- **Models that differ only in settings share one driver.** A preference guarded by the model shows only where it applies. An attribute cannot be conditional, so a variant-only attribute would sit empty on every other device: use a preference and a log line.\
  *Rule:* `settings-variants-share-driver` · SHOULD · drivers · review
- **Models with different capabilities get a driver each**, since capabilities are fixed in `metadata`. A first version may start with one generic driver when the variants share most capabilities, provided the parent's dispatch does not need restructuring to add a second.\
  *Rule:* `capability-variants-fan-out` · SHOULD · drivers · review

### Driver lifecycle

The platform defines what `configure()`, `initialize()`, `refresh()`, and `deviceTypeUpdated()` mean. Two project-specific rules:

- **`initialize()` is for work that must re-execute after hub startup.** The platform calls it on hub start, install, and as part of the `updated()` convergence. Use it for LAN/cloud reconnection, re-arming any housekeeping the hub doesn't already persist (repeating `schedule` jobs survive a reboot, but a one-shot `runIn` that falls due during the outage is dropped; see *What a reboot does to scheduled work*), and idempotent state/counter seeding. For a pure local-radio (Zigbee/Z-Wave) driver with no such startup work, omitting `initialize()` is fine — and is the common case for plugs, switches, sensors, and locks. **Don't add an empty stub or one that only calls `configure()`.** When `initialize()` is omitted, `configure()` becomes the convergence point: `installed()` routes to it (typically via `runInMillis` so it doesn't run inline with the install transaction), `updated()` does its `unschedule(); <preference writes>; configure()` sequence, and `deviceTypeUpdated()` calls `configure()`. When `initialize()` *is* present, call **`refresh()`, not `configure()`** from it — reconfiguring on each hub restart wastes radio bandwidth and can race with other devices joining the mesh.\
  *Rule:* `no-configure-on-startup` · MUST · drivers · review — `initialize()` calls `refresh()`, not `configure()`\
  *Rule:* `no-empty-initialize` · SHOULD · drivers · review — No empty `initialize()`, and none that only calls `configure()`
- **`deviceTypeUpdated()` should always be implemented.** The platform calls it when a device's driver type is switched. ([Driver switch](docs/hubitat-platform-devices.md#driver-switch)) The convention is to log the change at debug level (`logDebug "driver change detected"`) and *only* call `configure()` when the driver author judges a reconfigure is necessary on a driver change — typically local-radio drivers that must re-apply device-side reporting and defaults. Drivers with nothing to re-apply (virtual, cloud, log/probe helpers) implement the method as a debug-log-only stub.\
  *Rule:* `device-type-updated` · SHOULD · drivers · lint — Every driver implements `deviceTypeUpdated()`

### Socket drivers

For a driver that holds a WebSocket, an event stream or a raw socket open ([`interfaces.webSocket`](docs/hubitat-platform-http-lan.md#interfaceswebsocket)):

- **The status callback drives the reconnect.** `connect()` returns before the outcome is known; the outcome arrives in `webSocketStatus` (or the interface's equivalent).\
  *Rule:* `socket-status-drives-reconnect` · SHOULD · drivers · review
- **A flag that both a status callback and a command touch lives in a `@Field static` concurrent map keyed by device id**, not in `state`: the driver's own close, the time of the last message. The two run on different threads, and a driver's `state` is written back whole at method exit.\
  *Rule:* `socket-flags-in-memory` · MUST · drivers · review
- **A close the driver asked for does not reconnect.** Record it before calling `close()`, and have the status callback check the record.\
  *Rule:* `socket-own-close-no-reconnect` · SHOULD · drivers · review
- **Reconnect with a delay that doubles to a cap**, reset once the connection works again.\
  *Rule:* `socket-backoff` · SHOULD · drivers · review
- **The reconnect one-shot is a must-run timer** (`must-run-misfire`): losing it ends the connection for good.\
  *Rule:* `socket-reconnect-must-run` · MUST · drivers · review

### Zigbee parse skeleton

`parse(String description)` and `zigbee.parseDescriptionAsMap` are platform-standard. The project shape on top:

1. Outer dispatch on five paths: attribute report (`descMap.attrId != null`), ZDO command (`profileId == "0000"`), ZHA global command (`profileId == "0104"` with no `attrId`), enroll request, and zone status/report. Log unhandled cases at trace level — silent dropping makes new device behavior invisible.\
   *Rule:* `zigbee-parse-paths` · SHOULD · drivers · review — `parse()` dispatches on five paths and logs unhandled cases at trace
2. Inside the attribute-report path, **always iterate `descMap.additionalAttrs`** alongside the primary report. Zigbee batches related reports, and dropping them produces silent partial updates.\
   *Rule:* `zigbee-additional-attrs` · MUST · drivers · review — Always iterate `descMap.additionalAttrs`
3. Delegate per-cluster work to a `parseAttributeReport(descMap)` helper that outer-switches on `cluster`/`clusterInt`, inner-switches on `attrId`/`attrInt`, builds a `[name, value, unit, descriptionText, type]` map and calls `sendEvent(map)`, directly or through one helper. Don't return event maps from `parse()` for the platform to send: it leaves the event's "Produced by" column empty (see [Events](docs/hubitat-platform-events-state.md#events)).\
   *Rule:* `zigbee-send-event-direct` · SHOULD · drivers · review — Call `sendEvent` in the parser; don't return event maps from `parse()`

### Zigbee command building

Build a `List<String> cmds`, accumulate with the `zigbee.*` helpers, then dispatch with a small wrapper:\
*Rule:* `zigbee-hub-multi-action` · SHOULD · drivers · review — Send Zigbee commands as one `HubMultiAction`

```groovy
private void sendZigbeeCommands(List cmds) {
    hubitat.device.HubMultiAction hubAction =
        new hubitat.device.HubMultiAction(cmds, hubitat.device.Protocol.ZIGBEE)
    sendHubCommand(hubAction)
}
```

Manufacturer-specific clusters require `[mfgCode: '0xNNNN']` as the trailing parameter to `writeAttribute` / `readAttribute` / `configureReporting`. Easy to forget; silent failure when omitted.\
*Rule:* `zigbee-mfg-code` · MUST · drivers · review — `mfgCode` on every manufacturer-specific cluster operation

### Bidirectional setting↔event sync

When a device reports a state change for a value that is also exposed as a preference (display mode, LED color, lockout state, control mode), call `device.updateSetting('prefName', [value:..., type:...])` from the parser to keep the preferences UI consistent with the device. Without this, the UI silently drifts from reality.\
*Rule:* `setting-follows-device` · SHOULD · drivers · review — A preference the device also reports is updated from the parser

### `device.updateDataValue` for device metadata

Use `device.updateDataValue("key", "value")` for non-state metadata that should survive driver swaps: a driver switch keeps data values and clears `state`. ([Driver switch](docs/hubitat-platform-devices.md#driver-switch)) Use it for firmware version, MAC, UUID, runtime-discovered capability flags. Read with `device.getDataValue("key")`.\
*Rule:* `metadata-in-data-values` · SHOULD · drivers · review — Device metadata goes in data values, not `state`

This is distinct from `state` (scoped to the current driver, cleared when the driver changes, shown in the device page's State Variables card) and from attributes (event-bearing, dashboard-visible).

## Patterns To Avoid

Each pattern to avoid is a rule above. [`ARCHITECTURE_CHECKLIST.md`](ARCHITECTURE_CHECKLIST.md) lists them on one page; a deliberate exception is marked as *Exceptions* describes.

## Per-Project Architecture Guides

Project-level architecture guides inherit everything in this document and add their own specifics — request wrappers, UI primitives, hot paths, accepted tradeoffs, change-design rules, and pre-merge checklists.

When writing or reviewing a project's architecture guide, prefer extending or referencing this document over duplicating its contents. Existing examples:

- [`apps/HubInspector/ARCHITECTURE.md`](apps/HubInspector/ARCHITECTURE.md) — Hub Inspector app and SPA
- [`apps/LogMonitor/ARCHITECTURE.md`](apps/LogMonitor/ARCHITECTURE.md) — Log Monitor app and its bridge driver
