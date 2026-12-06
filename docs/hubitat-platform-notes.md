<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat Groovy and platform notes

What Groovy code running on the hub can do and see (the sandbox, `state`, events, scheduling, outbound HTTP, app pages and the platform objects) where Hubitat's documentation leaves it out, contradicts it or gets it wrong. The hub's HTTP surface, as a client off the hub sees it, is in [internal APIs](hubitat-internal-apis.md). Coding conventions are in `ARCHITECTURE.md`.

The official sources are the on-hub API reference (hub UI at `/hub/developerDocumentation`, one JSON page per id at `/developer-docs/{pageId}.json`, cited below as *on-hub `page-id`*) and the [developer documentation](https://docs2.hubitat.com/en/developer/overview). Don't restate them here: link to the documented part and record only what they omit or what differs. When a note contradicts the official docs, it says so and names the test that settled it.

Every fact carries an evidence mark ([EVIDENCE.md](EVIDENCE.md)). A `regression` mark names `apps/tests/test-architecture-claims.sh` or another test that re-checks the note: re-run them after each major firmware update and widen the marks' build ranges to the new build ([EVIDENCE.md](EVIDENCE.md#firmware-builds)).

What a built-in app or integration does (Climate Scheduler, Google Home, Rule Machine and others) is in [built-in apps](hubitat-builtin-apps.md).

- **The notes are split by subsystem into the files below.** Each file opens with its own list of sections.
  - The former `Platform behavior` section was split by subject: execution, `singleThreaded`, events, `state`, event limits, scheduling and reboots are in [hubitat-platform-events-state.md](hubitat-platform-events-state.md); what a code save runs is in [hubitat-platform-sandbox.md](hubitat-platform-sandbox.md); the async HTTP cap is in [hubitat-platform-http-lan.md](hubitat-platform-http-lan.md); a driver switch is in [hubitat-platform-devices.md](hubitat-platform-devices.md); and removing a device from app inputs is in [hubitat-platform-apps.md](hubitat-platform-apps.md).

## Files

| File | What it covers |
|---|---|
| [hubitat-platform-sandbox.md](hubitat-platform-sandbox.md) | What the sandbox allows, how Groovy and the JDK behave in it, what a code save runs, errors, the time, JSON and hex helpers, and the File Manager API. |
| [hubitat-platform-events-state.md](hubitat-platform-events-state.md) | How app and driver code is executed and serialized, how events are deduplicated, ordered and read back, `state`, `atomicState` and `@Field`, the event-queue and excessive-load limits, scheduling, reboots, location events and hub variables. |
| [hubitat-platform-apps.md](hubitat-platform-apps.md) | What only an app can do, `definition()` flags, controlling one app from another, app endpoints and child apps, settings an app writes, and app page rendering (`dynamicPage`, dark mode, labels, icon fonts). |
| [hubitat-platform-devices.md](hubitat-platform-devices.md) | The location, hub and device objects, device and app lookups, driver preferences, a driver switch, capabilities, thermostat modes, Command Retry, Zigbee and Matter `parse()` delivery, child devices and the built-in virtual drivers. |
| [hubitat-platform-http-lan.md](hubitat-platform-http-lan.md) | Outbound HTTP (`httpGet`, `asynchttp*`), `HubAction` over TCP and UDP, LAN messages, raw sockets, ping, `interfaces.eventStream`, `interfaces.mqtt`, telnet and `interfaces.webSocket`. |

## Former sections

Each heading below is a section this file used to hold, so that an old link to it still lands here; follow the link to where it is now.

### Sandbox and Groovy

Now in [hubitat-platform-sandbox.md § Sandbox and Groovy](hubitat-platform-sandbox.md#sandbox-and-groovy).

### Object introspection

Now in [hubitat-platform-sandbox.md § Object introspection](hubitat-platform-sandbox.md#object-introspection).

### MarkupBuilder (`mkp`) in the sandbox

Now in [hubitat-platform-sandbox.md § MarkupBuilder (`mkp`) in the sandbox](hubitat-platform-sandbox.md#markupbuilder-mkp-in-the-sandbox).

### Execution and concurrency

Now in [hubitat-platform-events-state.md § Execution and concurrency](hubitat-platform-events-state.md#execution-and-concurrency).

### Platform behavior

Now in [hubitat-platform-events-state.md § Events](hubitat-platform-events-state.md#events).

### What a code save runs

Now in [hubitat-platform-sandbox.md § What a code save runs](hubitat-platform-sandbox.md#what-a-code-save-runs).

### Errors in app and driver code

Now in [hubitat-platform-sandbox.md § Errors in app and driver code](hubitat-platform-sandbox.md#errors-in-app-and-driver-code).

### Location, hub and device objects

Now in [hubitat-platform-devices.md § Location, hub and device objects](hubitat-platform-devices.md#location-hub-and-device-objects).

### Rooms, device and app lookups, event history

Now in [hubitat-platform-devices.md § Rooms, device and app lookups, event history](hubitat-platform-devices.md#rooms-device-and-app-lookups-event-history).

### Time, JSON and hex helpers

Now in [hubitat-platform-sandbox.md § Time, JSON and hex helpers](hubitat-platform-sandbox.md#time-json-and-hex-helpers).

### Scheduling and sun times

Now in [hubitat-platform-events-state.md § Scheduling and sun times](hubitat-platform-events-state.md#scheduling-and-sun-times).

### Hub variables

Now in [hubitat-platform-events-state.md § Hub variables](hubitat-platform-events-state.md#hub-variables).

### Location events

Now in [hubitat-platform-events-state.md § Location events](hubitat-platform-events-state.md#location-events).

### Controlling one app from another

Now in [hubitat-platform-apps.md § Controlling one app from another](hubitat-platform-apps.md#controlling-one-app-from-another).

### Locale-aware date/time formatting

Now in [hubitat-platform-sandbox.md § Locale-aware date/time formatting](hubitat-platform-sandbox.md#locale-aware-datetime-formatting).

### App `definition()` flags

Now in [hubitat-platform-apps.md § App `definition()` flags](hubitat-platform-apps.md#app-definition-flags).

### Driver preferences

Now in [hubitat-platform-devices.md § Driver preferences](hubitat-platform-devices.md#driver-preferences).

### What only an app can do

Now in [hubitat-platform-apps.md § What only an app can do](hubitat-platform-apps.md#what-only-an-app-can-do).

### Capabilities

Now in [hubitat-platform-devices.md § Capabilities](hubitat-platform-devices.md#capabilities).

### Thermostat driver modes

Now in [hubitat-platform-devices.md § Thermostat driver modes](hubitat-platform-devices.md#thermostat-driver-modes).

### Command Retry

Now in [hubitat-platform-devices.md § Command Retry](hubitat-platform-devices.md#command-retry).

### Zigbee parse() delivery

Now in [hubitat-platform-devices.md § Zigbee parse() delivery](hubitat-platform-devices.md#zigbee-parse-delivery).

### Matter parse() delivery

Now in [hubitat-platform-devices.md § Matter parse() delivery](hubitat-platform-devices.md#matter-parse-delivery).

### App endpoints and child apps

Now in [hubitat-platform-apps.md § App endpoints and child apps](hubitat-platform-apps.md#app-endpoints-and-child-apps).

### Child devices

Now in [hubitat-platform-devices.md § Child devices](hubitat-platform-devices.md#child-devices).

### Settings written by an app

Now in [hubitat-platform-apps.md § Settings written by an app](hubitat-platform-apps.md#settings-written-by-an-app).

### Built-in virtual drivers

Now in [hubitat-platform-devices.md § Built-in virtual drivers](hubitat-platform-devices.md#built-in-virtual-drivers).

### HTTP subsystem

Now in [hubitat-platform-http-lan.md § HTTP subsystem](hubitat-platform-http-lan.md#http-subsystem).

### LAN `HubAction` over UDP

Now in [hubitat-platform-http-lan.md § LAN `HubAction` over UDP](hubitat-platform-http-lan.md#lan-hubaction-over-udp).

### `HubAction`, `HubMultiAction` and `Protocol`

Now in [hubitat-platform-http-lan.md § `HubAction`, `HubMultiAction` and `Protocol`](hubitat-platform-http-lan.md#hubaction-hubmultiaction-and-protocol).

### Preferences a driver reads before anything was saved

Now in [hubitat-platform-devices.md § Preferences a driver reads before anything was saved](hubitat-platform-devices.md#preferences-a-driver-reads-before-anything-was-saved).

### Smaller platform facts for drivers

Now in [hubitat-platform-devices.md § Smaller platform facts for drivers](hubitat-platform-devices.md#smaller-platform-facts-for-drivers).

### LAN messages, raw sockets and ping

Now in [hubitat-platform-http-lan.md § LAN messages, raw sockets and ping](hubitat-platform-http-lan.md#lan-messages-raw-sockets-and-ping).

### `interfaces.eventStream`, `interfaces.mqtt` and telnet

Now in [hubitat-platform-http-lan.md § `interfaces.eventStream`, `interfaces.mqtt` and telnet](hubitat-platform-http-lan.md#interfaceseventstream-interfacesmqtt-and-telnet).

### `interfaces.webSocket`

Now in [hubitat-platform-http-lan.md § `interfaces.webSocket`](hubitat-platform-http-lan.md#interfaceswebsocket).

### Admin UI icon fonts

Now in [hubitat-platform-apps.md § Admin UI icon fonts](hubitat-platform-apps.md#admin-ui-icon-fonts).

### App page rendering (`dynamicPage`)

Now in [hubitat-platform-apps.md § App page rendering (`dynamicPage`)](hubitat-platform-apps.md#app-page-rendering-dynamicpage).

### Dark mode

Now in [hubitat-platform-apps.md § Dark mode](hubitat-platform-apps.md#dark-mode).

### App label round-trip

Now in [hubitat-platform-apps.md § App label round-trip](hubitat-platform-apps.md#app-label-round-trip).

### File Manager API

Now in [hubitat-platform-sandbox.md § File Manager API](hubitat-platform-sandbox.md#file-manager-api).
