<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Log Monitor Architecture Guide

How Log Monitor is built, and the rules a change keeps. `README.md` says what the app does; this file says
where each piece of work runs and which code owns which data.

> **Read first:** [`/ARCHITECTURE.md`](../../ARCHITECTURE.md), the repo-wide rules. This guide adds Log
> Monitor's own on top; where the two disagree, the repo-wide rules win and this file is fixed.

## Files

- `LogMonitor.groovy`: the app. Filters, matching, the queued work, every output, masking and aliases.
- `LogMonitorBridge.groovy`: one child device per hub log socket. Receives frames and hands them to the app.
- `tests/`: offline tests that cut marked sections out of both files and run them without a hub, and the
  end-to-end test through the real bridge (`test-log-monitor-e2e.sh`).

Both ship as single files: a Hubitat library would not make a module boundary (repo-wide *Hubitat
libraries are not real modularity*). The boundaries below are kept by the rules, and by the static
sections the tests extract.

## Where work runs

| Stage | Runs on | May do | Must not |
|---|---|---|---|
| Bridge `parse()` | the socket's reader thread | count, a substring pre-filter, add to the frame queue | parse JSON, call the app, read `state` |
| Bridge `drain()` | a scheduled job every second while connected | parse a batch, call `parent.processLogEntry` | run past `DRAIN_BUDGET_MS` (800 ms) between frames |
| App `processLogEntry()` | the calling bridge's thread, several bridges at once | match, dedupe, rate-limit, count, queue the line | write `state` or `atomicState`, send, write a file |
| App `drain()` | whichever thread calls it: a bridge, a POST callback, a page, the minute tick | every stateful step: outputs, incidents, aliases, saves | hold the thread past `DRAIN_BUDGET_MS` (1 s): past it, `drainLater()` takes the rest |

One thread drains at a time (`DRAINING`); a caller that finds another draining leaves its work queued and
returns. Matched lines wait in `WORK` (at most `MAX_MATCH_ITEMS`); control work (POST results, peers,
prunes, name reads, the minute tick) is merged in `CONTROL` and `NAMES_WORK` so it cannot pile up.

No HTTP call in either file is synchronous. A remote hub that does not answer holds a sync caller about
128 s whatever the `timeout`, so the bridge's login and peer reads, the name reads and the POST output
are all `asynchttp*`, and their callbacks hand results to the queue.

## Subsystems and what each owns

| Subsystem | Owns | Persisted |
|---|---|---|
| Configuration (pages, `savePending*`, `migrateFilters`) | `state.bridges`, `state.filters`, the page settings | `state`, written from pages and `updated()` only |
| Ingress (`processLogEntry`, matching) | `RECENT_EVENTS`, `EVENTS_THIS_MINUTE`, `SLOW_PATTERNS`, `PATTERNS`, `ID_SETS` | no: losing them costs one window or minute |
| Queue and accounting (`queueWork`, `drain`, `count`) | `WORK`, `CONTROL`, `NAMES_WORK`, `COUNTS` | the counts, in `atomicState.drainState` |
| Notifications (incidents, budget, summaries) | `RUNTIME.incidents`, `sent`, `held` | `atomicState.drainState` |
| Privacy (masking, aliases, name reads) | `RUNTIME.aliases`, `seen`, the salt | `atomicState.nameAliases`, `nameSeen`, `aliasSalt` |
| File and POST outputs | `RUNTIME.backoff`, `fileErrors`, `fileTails`, `URL_CACHE` | the backoff, in `atomicState.drainState` |
| Bridge peers (loop guard across hubs) | `PEERS` | `atomicState.bridgePeers` |

Only the drain thread writes `atomicState`. Configuration writes `state` from pages and `updated()`; ingress
writes neither. Every `@Field static` map is keyed by app id (the bridge's by device id), and
`uninstalled()` removes the instance's keys.

## Rules for changes

1. **New stateful work goes through `queueWork`.** A new output, record or save is done on the drain
   thread, never in `processLogEntry` or a callback.
2. **Nothing holds a thread.** No sync HTTP, no `pauseExecution`, no loop that waits; long work is split
   across drain passes, and the drain budget stays.
3. **Ids, not positions.** A setting that belongs to a filter is named by the filter's id
   (`notifyDevices_f<id>`); a bridge's DNI is never used twice. Deleting one item never renames another's
   data.
4. **Every loss is counted.** A new place where a line can stop adds a counter that is a part of one of
   the balances in `accountingBalances`, so the main page shows it as lost, not as on its way.
5. **The sections the tests extract stay static.** Code between a section's start and its "End of …"
   marker (incidents, losses, masking, aliases, the bridge's pure helpers) uses no platform call and no
   `state`, so the offline tests can run it.
6. **The app cannot see a failed notification.** An exception inside a notification device's driver stays
   in that driver; the app counts the calls it made, not deliveries, and the README says so.

## Accepted trade-offs

- **The log file is rewritten whole** on each drain pass that adds rows: File Manager has no append. The
  size limit bounds the cost; two writers of one file lose rows, and the main page says so.
- **Dedupe and the per-minute limit are in memory.** A reboot or code update starts them over.
- **Line accounting and incident aggregation are part of the product.** The accounting is how a lost line
  is told from one still on its way, and how the tests check that nothing is lost; incidents keep a
  repeating fault to a few notifications. Both cost counter names and saved state, not time per line.
