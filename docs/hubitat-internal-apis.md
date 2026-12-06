<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat internal hub APIs

The hub as a client off the hub sees it: the admin HTTP endpoints, the websockets and the Diagnostic Tool on port 8081, with their payloads, authentication and status codes, and hub behavior that shows only through them. What Groovy code running on the hub can do is in [platform notes](hubitat-platform-notes.md); when an app calls one of these endpoints over loopback, the endpoint is described here and the in-app behavior there.

Hubitat documents only Maker API. The other endpoints drive the hub's admin UI, are unsupported and can change between firmware versions. Every fact carries an evidence mark ([EVIDENCE.md](EVIDENCE.md)).

`{hub_ip}` below is a placeholder for the hub's LAN address.

The notes are split by subject into the files below. Each file opens with its own list of sections.

## Files

| File | What it covers |
|---|---|
| [hubitat-internal-apis-admin.md](hubitat-internal-apis-admin.md) | Read-only inventory, hub settings, location and hub-variable admin, backups and CSV exports, the Diagnostic Tool on port 8081, code push and publish, File Manager, device discovery, creation, swap, commands and disabling. |
| [hubitat-internal-apis-logs-radio.md](hubitat-internal-apis-logs-radio.md) | The live log and event websockets and the Logs page endpoints, LAN messages to a driver on port 39501, Zigbee, Z-Wave and Matter radio health and topology, and the Troubleshooting Center. |
| [hubitat-internal-apis-apps.md](hubitat-internal-apis-apps.md) | Installing and configuring app instances, export, import and clone, app status, access tokens, the OAuth endpoints and the cloud relay, the native MCP gateway and Maker API. |

## Former sections

Each heading below is a section this file used to hold, so that an old link to it still lands here; follow the link to where it is now.

### Read-only inventory endpoints

Now in [hubitat-internal-apis-admin.md § Read-only inventory endpoints](hubitat-internal-apis-admin.md#read-only-inventory-endpoints).

### Hub settings and network test endpoints (write or act)

Now in [hubitat-internal-apis-admin.md § Hub settings and network test endpoints (write or act)](hubitat-internal-apis-admin.md#hub-settings-and-network-test-endpoints-write-or-act).

### LAN messages to a driver (port 39501)

Now in [hubitat-internal-apis-logs-radio.md § LAN messages to a driver (port 39501)](hubitat-internal-apis-logs-radio.md#lan-messages-to-a-driver-port-39501).

### Radio health and topology

Now in [hubitat-internal-apis-logs-radio.md § Radio health and topology](hubitat-internal-apis-logs-radio.md#radio-health-and-topology).

### Troubleshooting Center (2.5.3)

Now in [hubitat-internal-apis-logs-radio.md § Troubleshooting Center (2.5.3)](hubitat-internal-apis-logs-radio.md#troubleshooting-center-253).

### Process monitor / auto-reboot controls

Now in [hubitat-internal-apis-admin.md § Process monitor / auto-reboot controls](hubitat-internal-apis-admin.md#process-monitor--auto-reboot-controls).

### Platform versions and the Diagnostic Tool (port 8081)

Now in [hubitat-internal-apis-admin.md § Platform versions and the Diagnostic Tool (port 8081)](hubitat-internal-apis-admin.md#platform-versions-and-the-diagnostic-tool-port-8081).

### Code push details

Now in [hubitat-internal-apis-admin.md § Code push details](hubitat-internal-apis-admin.md#code-push-details).

### Live logs and events

Now in [hubitat-internal-apis-logs-radio.md § Live logs and events](hubitat-internal-apis-logs-radio.md#live-logs-and-events).

### Logs page endpoints

Now in [hubitat-internal-apis-logs-radio.md § Logs page endpoints](hubitat-internal-apis-logs-radio.md#logs-page-endpoints).

### Install an app instance

Now in [hubitat-internal-apis-apps.md § Install an app instance](hubitat-internal-apis-apps.md#install-an-app-instance).

### Cross-hub publish

Now in [hubitat-internal-apis-admin.md § Cross-hub publish](hubitat-internal-apis-admin.md#cross-hub-publish).

### App configuration (add/remove devices, change settings)

Now in [hubitat-internal-apis-apps.md § App configuration (add/remove devices, change settings)](hubitat-internal-apis-apps.md#app-configuration-addremove-devices-change-settings).

### Climate scheduler JSON API

Now in [hubitat-internal-apis-apps.md § Climate scheduler JSON API](hubitat-internal-apis-apps.md#climate-scheduler-json-api).

### File Manager files over HTTP

Now in [hubitat-internal-apis-admin.md § File Manager files over HTTP](hubitat-internal-apis-admin.md#file-manager-files-over-http).

### Device discovery

Now in [hubitat-internal-apis-admin.md § Device discovery](hubitat-internal-apis-admin.md#device-discovery).

### Per-device event history

Now in [hubitat-internal-apis-admin.md § Per-device event history](hubitat-internal-apis-admin.md#per-device-event-history).

### Device state variables (driver `state`)

Now in [hubitat-internal-apis-admin.md § Device state variables (driver `state`)](hubitat-internal-apis-admin.md#device-state-variables-driver-state).

### Create new app/driver types

Now in [hubitat-internal-apis-admin.md § Create new app/driver types](hubitat-internal-apis-admin.md#create-new-appdriver-types).

### Device creation (virtual devices)

Now in [hubitat-internal-apis-admin.md § Device creation (virtual devices)](hubitat-internal-apis-admin.md#device-creation-virtual-devices).

### Hub CSV endpoints

Now in [hubitat-internal-apis-admin.md § Hub CSV endpoints](hubitat-internal-apis-admin.md#hub-csv-endpoints).

### Hub database backups

Now in [hubitat-internal-apis-admin.md § Hub database backups](hubitat-internal-apis-admin.md#hub-database-backups).

### Device swap and replace

Now in [hubitat-internal-apis-admin.md § Device swap and replace](hubitat-internal-apis-admin.md#device-swap-and-replace).

### Export, Import and Clone of app instances

Now in [hubitat-internal-apis-apps.md § Export, Import and Clone of app instances](hubitat-internal-apis-apps.md#export-import-and-clone-of-app-instances).

### Hub UI over HTTPS

Now in [hubitat-internal-apis-admin.md § Hub UI over HTTPS](hubitat-internal-apis-admin.md#hub-ui-over-https).

### Hub details and location settings

Now in [hubitat-internal-apis-admin.md § Hub details and location settings](hubitat-internal-apis-admin.md#hub-details-and-location-settings).

### Hub variables admin API

Now in [hubitat-internal-apis-admin.md § Hub variables admin API](hubitat-internal-apis-admin.md#hub-variables-admin-api).

### Run a device command (no Maker API)

Now in [hubitat-internal-apis-admin.md § Run a device command (no Maker API)](hubitat-internal-apis-admin.md#run-a-device-command-no-maker-api).

### Disable or enable a device

Now in [hubitat-internal-apis-admin.md § Disable or enable a device](hubitat-internal-apis-admin.md#disable-or-enable-a-device).

### App instance status

Now in [hubitat-internal-apis-apps.md § App instance status](hubitat-internal-apis-apps.md#app-instance-status).

### App access tokens

Now in [hubitat-internal-apis-apps.md § App access tokens](hubitat-internal-apis-apps.md#app-access-tokens).

### App OAuth endpoint authentication (`Bearer` header)

Now in [hubitat-internal-apis-apps.md § App OAuth endpoint authentication (`Bearer` header)](hubitat-internal-apis-apps.md#app-oauth-endpoint-authentication-bearer-header).

### Cloud relay response size limit

Now in [hubitat-internal-apis-apps.md § Cloud relay response size limit](hubitat-internal-apis-apps.md#cloud-relay-response-size-limit).

### Cloud relay connection lost

Now in [hubitat-internal-apis-apps.md § Cloud relay connection lost](hubitat-internal-apis-apps.md#cloud-relay-connection-lost).

### Native MCP gateway (`/mcp`)

Now in [hubitat-internal-apis-apps.md § Native MCP gateway (`/mcp`)](hubitat-internal-apis-apps.md#native-mcp-gateway-mcp).

### Code tools

Now in [hubitat-internal-apis-apps.md § Code tools](hubitat-internal-apis-apps.md#code-tools).

### Event resources and request limits

Now in [hubitat-internal-apis-apps.md § Event resources and request limits](hubitat-internal-apis-apps.md#event-resources-and-request-limits).

### Maker API specifics

Now in [hubitat-internal-apis-apps.md § Maker API specifics](hubitat-internal-apis-apps.md#maker-api-specifics).

### Status codes

Now in [hubitat-internal-apis-apps.md § Status codes](hubitat-internal-apis-apps.md#status-codes).

### Device commands with arguments

Now in [hubitat-internal-apis-apps.md § Device commands with arguments](hubitat-internal-apis-apps.md#device-commands-with-arguments).

### Device events via Maker API

Now in [hubitat-internal-apis-apps.md § Device events via Maker API](hubitat-internal-apis-apps.md#device-events-via-maker-api).

### Maker API additions in 2.4.4 (HAR NEEDED before consumption)

Now in [hubitat-internal-apis-apps.md § Maker API additions in 2.4.4](hubitat-internal-apis-apps.md#maker-api-additions-in-244).
