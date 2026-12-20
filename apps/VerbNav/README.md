<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# VerbNav — Hubitat UI prototype

A single-page reimagining of the Hubitat hub UI, organized around five **verbs** that describe what you actually want to do, rather than the platform's object-centric menu structure.

| Verb         | What lives here                                            |
|--------------|------------------------------------------------------------|
| **Connect**  | Devices — radios, status, rooms, drivers in use            |
| **Automate** | Installed apps and rules                                   |
| **Monitor**  | Live event/log stream, device events                       |
| **Maintain** | Hub health, memory, CPU, temperature, backups              |
| **Extend**   | User drivers and user apps installed on the hub            |

## Files

- `verb_nav_prototype.html` — the entire UI (HTML + CSS + JS, no build step)

## Running it

(The local dev proxy `serve.py` was removed.)

### Running from the hub

Upload `verb_nav_prototype.html` to the hub's File Manager. Open it at `http://<hub-ip>/local/verb_nav_prototype.html`. Same-origin requests, no proxy needed.

`detectHubBase()` at the top of the script uses relative paths when served from the hub or from a LAN IP, and the configured hub IP otherwise. The IP is editable via the gear icon and persisted in `localStorage`.

## Hub API surface used

Read-only `/hub2/*` endpoints for the bulk of the data — `devicesList`, `appsList`, `userDeviceTypes`, `userAppTypes`, `hubData`, `networkConfiguration`, `hubMeshJson`, `localBackups`, `cloudBackups`, plus per-radio status and CPU/memory/temperature. Real-time log stream over the `/logsocket` WebSocket.

## Status

Prototype. Tested against hub firmware **2.5.0.107** (`TESTED_VERSION` constant in the script); a banner is shown when running against a different version. No write/configure paths are implemented.
