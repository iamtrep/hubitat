<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Platform docs

What the Hubitat hub does where its documentation is silent or wrong. Each fact carries a mark saying how it is known.

| Doc | Holds |
|---|---|
| [hubitat-internal-apis.md](hubitat-internal-apis.md) | The index of the three internal-API files below; it holds no facts |
| [hubitat-internal-apis-admin.md](hubitat-internal-apis-admin.md) | The hub as a client off the hub sees it, admin side: inventory, hub settings, location and hub variables, backups, port 8081, code push and publish, File Manager, device discovery, creation, swap and commands |
| [hubitat-internal-apis-logs-radio.md](hubitat-internal-apis-logs-radio.md) | The live log and event websockets, the Logs page endpoints, LAN messages on port 39501, Zigbee, Z-Wave and Matter health and topology, the Troubleshooting Center |
| [hubitat-internal-apis-apps.md](hubitat-internal-apis-apps.md) | App instances over HTTP: install, configure, export and clone, status, access tokens, OAuth endpoints and the cloud relay, the native MCP gateway, Maker API |
| [hubitat-platform-notes.md](hubitat-platform-notes.md) | The index of the five platform files below; it holds no facts |
| [hubitat-platform-sandbox.md](hubitat-platform-sandbox.md) | What Groovy code on the hub can do and see, runtime side: the sandbox, Groovy and the JDK, what a code save runs, errors, the time, JSON and hex helpers, the File Manager API |
| [hubitat-platform-events-state.md](hubitat-platform-events-state.md) | Execution and concurrency, `singleThreaded`, events, `state`, `atomicState` and `@Field`, event limits, scheduling, reboots, location events, hub variables |
| [hubitat-platform-apps.md](hubitat-platform-apps.md) | What only an app can do, `definition()` flags, one app controlling another, app endpoints and child apps, settings, app pages (`dynamicPage`) |
| [hubitat-platform-devices.md](hubitat-platform-devices.md) | The location, hub and device objects, lookups, driver preferences, capabilities, thermostat modes, `parse()` delivery, child devices, built-in virtual drivers |
| [hubitat-platform-http-lan.md](hubitat-platform-http-lan.md) | Outbound HTTP, `HubAction`, LAN messages, raw sockets, ping, `interfaces.eventStream`, `interfaces.mqtt`, telnet and `interfaces.webSocket` |
| [hubitat-builtin-apps.md](hubitat-builtin-apps.md) | What a built-in app or integration does: Climate Scheduler, Google Home, Rule Machine, … |
| [hubitat-zigbee-helper.md](hubitat-zigbee-helper.md) | The `zigbee` object injected into drivers, and ZDO |
| [hubitat-device-reference.md](hubitat-device-reference.md) | Per-device and per-vendor protocol facts: cluster maps, encodings, quirks; and the hub models' hardware |
| [EVIDENCE.md](EVIDENCE.md) | Which file a fact belongs in, and how its evidence is marked |
| [logging-emoji-scheme.md](logging-emoji-scheme.md) | The emoji used in app and driver logs |
| [adr/](adr/README.md) | Architecture decision records: why a contested rule in `ARCHITECTURE.md` is what it is |
