<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hub Inspector

A comprehensive diagnostic dashboard for Hubitat Elevation hubs. Provides real-time and historical visibility into devices, apps, network health, performance, and configuration — all in a single web UI served directly from your hub.

<!-- AUTO:hubinspector-version -->
**Current version:** 6.6.1
<!-- /AUTO -->

---

## Table of Contents

1. [Installation](#installation)
2. [Opening the Dashboard](#opening-the-dashboard)
3. [Updating](#updating)
4. [Testing Status and Known Issues](#testing-status-and-known-issues)
5. [Dashboard Tab](#dashboard-tab)
6. [Devices Tab](#devices-tab)
7. [Apps Tab](#apps-tab)
8. [Code Tab](#code-tab)
9. [Network Tab](#network-tab)
10. [Health Tab](#health-tab)
11. [Performance Tab](#performance-tab)
12. [Snapshots Tab](#snapshots-tab)
13. [Radio Capture Tab](#radio-capture-tab)
14. [Device Usage Audit](#device-usage-audit)
15. [Settings Tab](#settings-tab)
16. [AI and Forum Export](#ai-and-forum-export)
17. [Alerts & Warnings Reference](#alerts--warnings-reference)
18. [REST API](#rest-api)

---

## Installation

You only need to install one file — the Groovy app. The app downloads and installs its own web dashboard onto the hub.

### Step 1 — Install the Groovy app

1. In the Hubitat admin UI, go to **Apps Code → + New App**
2. Paste the contents of `HubInspector.groovy`, or use the **Import** button with this URL:
   ```
   https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/HubInspector/HubInspector.groovy
   ```
3. Click **Save**

You don't need to enable OAuth by hand — the app enables OAuth for itself the first time it needs it (see Step 2).

### Step 2 — Create an app instance

1. Go to **Apps → + Add User App → Hub Inspector**
2. On first run the app initializes, **enables its own OAuth**, and automatically downloads its web dashboard to the hub's File Manager — you don't need to install that file or touch OAuth yourself. (The dashboard talks to the app over OAuth-protected API calls, so OAuth must be on; the app turns it on for you.)
3. Click **Done**, then re-open Hub Inspector from the Apps list. The main page shows an **Open Dashboard** link.

> **Note:** In the rare case the app can't enable OAuth itself, it shows instructions to enable it manually from the **Apps Code → Hub Inspector → OAuth** page.

---

## Opening the Dashboard

From the Hubitat admin UI: **Apps → Hub Inspector → Open Dashboard**

The dashboard URL follows the pattern:
```
http://{hub-ip}/apps/api/{app-id}/ui.html?access_token={token}
```

The dashboard also works at any other local address of the hub, such as a hostname, `https://` or port 8080. Bookmark this URL for direct access. The access token is tied to the app instance and does not expire. If the URL leaks, **Reset access token** under the link gives a new one, after a confirmation: the old URL, bookmarks of it and open tabs stop working, and so does a Multi-Hub Inventory peer that uses it: paste the new **URL for Multi-Hub Inventory**, shown folded under the link, into that peer.

An **ⓘ** next to a label or an alert explains it: what the figure is, where it comes from, and the threshold Hub Inspector colours it by. Click or tap it, or focus it and press Enter; Esc or a click outside closes it. The explanation links to the matching section of this document.

---

## Updating

### Check for updates
The Dashboard tab shows the current App Version and UI Version, plus a banner when a newer release is on GitHub. **Check for updates** downloads the UI that matches the installed app version.

When a newer release is published on GitHub, the app appends a green **update available** badge to its label on the Apps list, so you can spot an available update without opening the app. The badge is reconciled daily (and whenever the app re-initializes) and clears itself once the installed code catches up.

### Updating the Groovy app
On hub firmware 2.5.3.103 or later, the update banner on the app page and on the dashboard has an **Update now** button. It replaces the app code with the GitHub release, re-initializes the app and installs the matching UI. If the hub refuses the update, the banner says so and the Import route below still works.

Otherwise, use **Apps Code → Hub Inspector → Import** (same import URL as above). After saving, open the app and click **Done**, or open the dashboard.

> **Upgrade floor:** v5.77.0 removed the one-shot storage migrations for pre-v5.33.0 storage
> formats. Upgrading from a version older than 5.33.0? Install any 5.7x release ≤ 5.76.x first —
> it rewrites checkpoint storage on first run. Legacy snapshots are never rewritten: snapshots
> saved before the connection-type format (pre-v5.13) display without connection/integration
> breakdowns and are best deleted and re-captured.

### Running without GitHub
**Check GitHub for new releases and download the dashboard page** (app settings, **Updates**) is on by default. Turn it off and the app makes no request to GitHub: no release check, no **update available** badge, no **Update now** button and no UI download. Update the app with **Apps Code → Hub Inspector → Import** or by pasting the code, then upload the matching `hub_inspector_ui.html` to File Manager as `hub_diagnostics_ui.html`.

### Updating the UI
The app keeps the UI in sync with the app version automatically: a nightly job downloads the latest UI from GitHub and installs it once its version matches the installed app. In practice: after updating the Groovy app code, open the app preferences once and re-save (or wait for the nightly job) and the matching UI will install automatically. You can also trigger an immediate sync via **Check for updates** on the Dashboard tab.

---

## Testing Status and Known Issues

Hub Inspector has run on a handful of hubs, so many setups have never been tested. If yours is one of them, your reports help the most.

### Tested on

* Hubs: C-7 and C-8 Pro, firmware 2.5.2.
* Troubleshooting Center card: one C-8 Pro on firmware 2.5.3.123 only.
* Z-Wave: the classic stack, on meshes of 3 to 10 devices.
* Zigbee: 8 to 110 devices per hub.
* Matter: 2 to 6 devices per hub.
* Hub Mesh: one pair of hubs.
* Temperature: all test hubs use °C.

### Needs testing

* **Z-Wave Long Range.** No test hub has LR devices. Version 6.1.1 fixes LR devices being listed as ghost nodes, reported by a user.
* **Z-Wave JS.** The Z-Wave JS cards on the Network tab and the Z-Wave JS section of the device audit have only run on a hub with no Z-Wave devices. On the Radio Capture tab, Z-Wave JS capture has only seen a mesh with no devices. It shows each message's direction and type, and the message text as-is.
* **Larger Z-Wave meshes.** Ghost-node detection and the problem-node list (failed nodes, and nodes with a failure rate above 1%) have only run on small meshes. The 1% threshold has not been compared against real meshes.
* **Hub Mesh** with more than two hubs.
* **C-5 and C-8 hubs**, older firmware, and hubs set to °F.

### Known issues

* The device audit and performance checkpoints put a heavy load on the hub. Run the audit when the hub is quiet. On a busy hub a scheduled checkpoint can time out; the app retries once.
* The dashboard doesn't open through the Hubitat cloud link. The page is about 414 KB, and the cloud link carries at most 128 KB. Open the dashboard from your home network.

### How to help

If you have Z-Wave Long Range or Z-Wave JS devices, a short capture helps finish that support. On the Radio Capture tab, open Z-Wave, click **Start capture**, operate a few Z-Wave devices, then click **Stop capture** and **Download**. Send the file by private message on the forum.

### Reporting a problem

Post in the [Hub Inspector forum thread](https://community.hubitat.com/t/beta-hub-inspector-a-diagnostics-dashboard-that-runs-on-your-hub/166689) with:

1. The app version, shown on the Dashboard tab.
2. Your hub model and firmware version.
3. What you did, what you expected, and what happened. A screenshot helps.
4. Any Hub Inspector errors from **Logs**.

The **Copy for AI or Forum** button on the Dashboard copies a summary of your hub that you can paste into your post. Device, app and hub names are replaced with aliases; to post real names, turn off **Obfuscate device/app names in the AI/forum export** in the Settings tab.

For Z-Wave problems, also open `http://<hub-ip>/hub/zwaveDetails/json` in a browser, save the page, and send it by private message. It lists your devices, so don't post it publicly.

You can also open an issue on [GitHub](https://github.com/hubitrep/hubitat/issues).

---

## Dashboard Tab

A summary of hub health at a glance.

The header bar contains a **Docs ↗** link (this document), a **Diagnostic Tool ↗** link to the hub's recovery tool on port 8081, an **App Page ↗** link to this app's page in the hub, and a **↻ Refresh** button that forces a full re-fetch and re-render of whichever tab is currently open.

**Hub Information** — Hardware model, firmware version, hub ID, IP address, Zigbee ID, location, current mode, time zone.

**Overview** — Device counts: total, active, inactive, disabled. Installed apps: total, built-in, community. Device counts and the installed-app total are linked to the filtered list.

**Resources** — Free OS memory, CPU load (5-minute average), hub temperature, and database size. Values are color-coded against configurable thresholds (see [Settings](#settings-tab)). The card header shows when these values were read; **Refresh** reads them again. Nothing refreshes in the background.

**Connection Types / Integrations** — Two independent breakdowns. **Connection** is how the hub reaches each device — the specific radio for commissioned devices (Zigbee, Z-Wave, Matter, Bluetooth), HomeKit for HAP-commissioned accessories, plus LAN (Direct), LAN (Bridge), Cloud, Virtual, and Hub Mesh. **Integrations** counts only devices managed by a parent integration (an app or a parent device) — e.g. Lutron, Blink, Kasa; standalone devices aren't listed here, so this breakdown won't sum to the device total. Counts are linked to the device list filtered to that group.

**Platform Alerts** — A roll-up of hub health: alerts reported by the Hubitat hub itself (load warnings, radio crashes, backup failures, etc.), threshold-based alerts derived in the browser from the configured thresholds (memory, CPU, temperature), Z-Wave radio health (ghost / failed / problem nodes and radio-firmware-update), hub-firmware and app-update status, and messages from `/hub/messages` (info-severity). This same roll-up drives the **alert-aware favicon** (a colored dot on the browser tab showing the highest active severity) and the Health tab's *Alerts* list. Device-inventory conditions — low battery, stale devices, and chatty devices — are shown on their own tabs (Devices / Performance), **not** in this roll-up or the favicon. See [Alerts & Warnings Reference](#alerts--warnings-reference) for the full list.

**Hub Firmware** — When `/hub/cloud/checkForUpdate` reports an upgrade is available, an orange badge appears with the current version, the available version, and a link to the release notes. A beta release is tagged **(beta)** and raised as an info alert, not a warning. The card also lists the platform versions stored on the hub that the Diagnostic Tool can restore, and the stable fallback version, read from the Diagnostic Tool on port 8081. A **Download stable** button fetches the latest stable release of a version line (for example 2.5.1) so it becomes restorable; the download takes 1–2 minutes and temporarily uses several hundred MB of the hub's free memory. A link opens the Diagnostic Tool, which asks for the hub's MAC address (shown under Settings → Hub Details). The update check and the version list are cached for 1 hour; a download refreshes the list.

**Reports** — Buttons to generate a full HTML report or open a Markdown export to paste into a forum post or an AI chat (see [AI and Forum Export](#ai-and-forum-export)).

---

## Devices Tab

A full inventory of every device on the hub.

**Summary cards** — Total devices with active/inactive/disabled counts (the inactivity threshold is shown). Parent/child/Hub Mesh/battery device counts. A device counts as battery-powered when it reports a `battery` level, when its `powerSource` is `battery`, or when it is a Z-Wave node that sleeps (for drivers without the Battery capability, such as Aeon Minimote). Connection type and integration breakdown tables.

**Device Types** — Device count per driver type.

**Device Audit card** — Sits below the Device Summary card. Contains the **Generate Device Audit** button that triggers the per-device cross-reference scan; on completion a **View report** link opens the result. See [Device Usage Audit](#device-usage-audit) for details on what the audit produces.

**Device table** columns:

| Column | Description |
|---|---|
| ID | Hubitat device ID |
| Label (Name) | The device's display name — its label, or the device name when unlabeled; linked to the device edit page |
| Type | Driver type; community drivers are linked to the driver editor |
| Connection | How the hub reaches the device: Zigbee, Z-Wave, Matter, Bluetooth, HomeKit, LAN (Direct), LAN (Bridge), Cloud, Virtual, Hub Mesh |
| Integration | The parent integration that manages the device (Lutron, Blink, Kasa, …); blank for standalone devices |
| Room | Assigned room |
| Status | Active / Inactive / Disabled badge |
| Last Activity | Timestamp or "Never" |
| Battery | Percentage, color-coded; blank for non-battery devices and for battery devices that have not reported a level |
| Parent | Parent app or device, if any |

### Device Classification

Two independent axes are inferred from Hubitat's device metadata:

- **Connection** — how the hub reaches the device. Radio flags give the specific radio (Zigbee, Z-Wave, Matter, Bluetooth); otherwise Hubitat's LAN flag gives `LAN`, with `Virtual` and `Hub Mesh` from their own flags. `Cloud` is shown only where it is known: a few built-in cloud drivers and integrations (Ecobee, OpenWeatherMap, Pushover, Mobile App) and your own entries in a File Manager config file. A small built-in table also corrects the LAN bridges the flag can't infer — Philips Hue, Lutron, Bond, plus AirPlay. Anything left unresolved, including an app's child device with no LAN flag, shows **Other**; add a config entry to name its connection.
- **Integration** — *only* devices managed by a parent integration (a parent app, or a parent device created by one) get an integration name (its app/parent name). A bare driver — a radio device, a standalone cloud/LAN device, a virtual device — is **not** an integration, so this column is blank for it. (Hubitat treats integrations as apps, not drivers.)

#### Customizing classification with the override file

When the automatic rules above get one of your integrations wrong, correct it with an optional File Manager config file, `hub_inspector_integration_overrides.json`. Most integrations need no entry — add one only when the derived connection type or integration name is wrong for yours.

Each entry's key is a substring matched (**case-insensitively** — the app lowercases keys for you) against a device's parent-app name, or — for a standalone device with no parent app — its driver type name. An entry may set either or both of:

- `conn` — the connection type, one of `homekit`, `lan_direct`, `lan_bridge`, `cloud`, `virtual`, `hubmesh`, `other` (the radio types `zigbee`/`zwave`/`matter`/`bluetooth` are detected automatically and don't need overriding). Use it when the LAN flag derives the wrong type (e.g. a LAN bridge whose child devices look like `lan_direct`, or a cloud integration shown as Other).
- `name` — the integration display name, and the **opt-in that says "this device is part of an integration."** Use it to group several driver types under one integration — e.g. `Foo Switch`, `Foo Dimmer`, `Foo Pico` all reporting as a single "Foo".

**`conn` alone vs `conn` + `name`:**

- **`conn` only** — a connection-type-only override. The device is treated as **standalone** (not part of any integration): it's counted in the Connection Types breakdown but **omitted from the Integrations breakdown**. Use this for single cloud/LAN drivers like Awair or Pushover that aren't really an "integration." (Because standalone devices are omitted there, the Integrations counts won't sum to the device total — that's expected.)
- **`conn` + `name`** — labels the device as belonging to the named integration and groups it in the Integrations breakdown.

```json
{
  "awair":    { "conn": "lan_direct" },
  "pushover": { "conn": "cloud" },
  "blinkapi": { "conn": "cloud", "name": "Blink API" }
}
```

Here `awair` and `pushover` set only the connection type, so those devices stay standalone. `blinkapi` also sets a name, so its devices are grouped as the "Blink API" integration. The file must be plain JSON, with no comments.

To apply:

1. Create the file with your entries. To turn an entry off without deleting it, put `_` in front of its key.
2. Upload the file to the hub's **File Manager** as `hub_inspector_integration_overrides.json`. Versions before 6.1.2 used the name `hub_diagnostics_integration_overrides.json`; the app still reads a file with that name when the new one is absent.
3. Open Hub Inspector and **Save** the Settings page to reload it.

Your entries overlay the built-in table; on a key collision, yours wins.

Community driver authors can force a specific classification by calling `updateDataValue` in the driver:

```
updateDataValue("hubdiag:conn", "cloud")       // cloud integration
updateDataValue("hubdiag:conn", "lan_direct")  // direct LAN integration
updateDataValue("hubdiag:conn", "lan_bridge")  // LAN bridge (hub-based) integration
updateDataValue("hubdiag:conn", "virtual")     // virtual device
updateDataValue("hubdiag:conn", "homekit")     // HomeKit-commissioned accessory
```

This value is read during device enrichment and cached. Use **Clear Enrichment Cache** (Settings → Maintenance) after changing a data value for it to take effect.

**Low Battery Alerts** — Devices below the configured battery threshold are listed separately above the main table.

**Stale Devices** — Devices with no activity for more than 2× the inactivity threshold (default: 14 days) are shown in a separate card. These could have lost connectivity or been abandoned.

---

## Apps Tab

A flat, sortable table of all installed app instances, including built-in system apps and community apps.

**Columns:**

| Column | Description |
|---|---|
| App | Instance name, linked to its configure page (or status page for platform apps) |
| Type | App type name, linked to its code for community apps |
| Source | **Platform** (hub system app) / **Community** (HPM/user) / **Built-in** (Hubitat) |
| Menu | Menu category if firmware ≥ 2.5.0.x: Automations / Integrations / Apps |
| Role | **Parent (N)** if the app has N child instances; **Child of [parent name]** if it is a child |
| Status | **Disabled** badge if the app is disabled |

The table is sortable and filterable. Hidden apps and setting-only apps (no user-visible instance) are excluded.

---

## Code Tab

The canonical place for all user-installed source code on this hub. The Apps and Devices tabs show installed *instances*; this tab shows the *source code* those instances are built from, plus user-defined libraries, bundles, and hub variables.

**Code Summary** — Top-of-tab metrics: App Types, Driver Types, Bundles, Libraries, Hub Variables.

**User App Types** (`/hub2/userAppTypes`) — Sortable + filterable table of every user-installed app type:

| Column | Description |
|---|---|
| App Type | Name, linked to `/app/editor/<id>` |
| Namespace | Author/maintainer namespace |
| OAuth | Green badge when OAuth is enabled on this app type |
| Instances | Count of installed instances of this app type — installed-instance names appear in a hover tooltip |
| Last Modified | YYYY-MM-DD |

**User Driver Types** (`/hub2/userDeviceTypes`) — Same shape, for driver code:

| Column | Description |
|---|---|
| Driver Type | Name, linked to `/driver/editor/<id>` |
| Namespace | Author/maintainer namespace |
| Capabilities | Count — capability list appears in a hover tooltip |
| Devices | Count of devices using this driver — device names appear in a hover tooltip |
| Last Modified | YYYY-MM-DD |

**User Bundles** (`/hub2/userBundles`) — Bundles installed via Hubitat Package Manager or manually:

| Column | Description |
|---|---|
| Bundle | Bundle name |
| Namespace | Bundle namespace |
| Contents | Free-form contents summary (lists apps/drivers/libraries inside the bundle) |
| Visibility | Public / Private badge |

**User Libraries** (`/hub2/userLibraries`) — Reusable Groovy libraries that apps and drivers can include:

| Column | Description |
|---|---|
| Library | Name, linked to `/library/editor/<id>` |
| Namespace | Library namespace |
| Author | Library author |
| Version | Numeric version |
| Description | Short description |
| Used by Drivers | Count — driver names appear in a hover tooltip |
| Used by Apps | Count — app names appear in a hover tooltip |
| Updated | YYYY-MM-DD |

**Hub Variables** — Read directly via Hubitat's `getAllGlobalVars()` platform API (no Hub Variables app instance required). Shows "API not available on this firmware" on older firmware.

| Column | Description |
|---|---|
| Name | Variable name |
| Type | string / integer / decimal / boolean / datetime |
| Value | Current value, rendered as monospace code. Left out of saved HTML reports: File Manager serves them without a login |
| Last Updated | Timestamp if exposed by the platform |

---

## Network Tab

Detailed status for all network interfaces and radio protocols. Card order: **Radio Health Badges → Network Configuration → Zigbee → Z-Wave → Matter → Hub Mesh → mDNS Discovery**.

### Radio Health Badges

Strip at the very top with a badge for **Z-Wave, Zigbee, Matter, and Hub Mesh** — each in a three-state DISABLED / ONLINE / OFFLINE model, always shown so you can see what's actually enabled at a glance. Z-Wave and Zigbee combine the enabled flag with `/hub/zwave/healthStatus` / `/hub/zigbee/healthStatus`; Matter folds in `networkState`; Hub Mesh reports OFFLINE if any peer is offline (no peers ⇒ ONLINE). Version-gated to firmware ≥ 2.4.1.154; on older firmware the card is not rendered.

### Network Configuration

- IP address, connection type (DHCP/static), gateway, subnet, DNS
- Ethernet / WiFi status; if WiFi is active, the WiFi network name
- **NTP Server** — current time-source IP, or "(not configured)" when unset
- **Limited Access** — green when the hub UI is limited to an allowlist of IPs and subnets (with the entries listed), orange-warn when off ("any LAN IP can reach the hub UI")
- **Extra Allowed Subnets** — non-private subnets the hub also accepts connections from, or "None (private ranges always allowed)"
- **DNS Fallback** — Enabled / Disabled
- **Local Hostname** — the hub's `.local` name, and whether the hub redirects a browser that opens it by that name to its IP address or answers under the name. Shown on firmware that has the setting (2.5.3).
- **Hubitat Cloud** — Enabled, or "Disabled (local-only)" when the hub is configured for local-only operation

Shows a warning if both Ethernet and WiFi are active simultaneously (known to cause instability on some hub models).

### Zigbee

- Radio status (enabled, healthy, channel, PAN ID, device count, join mode, power level)
- **Sent by Hub** (firmware 2.5.3.148 and later): the Zigbee messages the hub has sent since it started, and their rate per minute. It counts the commands drivers and apps send and the hub's replies to devices, not the hub's own network management, so it is not the total Zigbee traffic. The hub lists this count as a "This hub" device; Hub Inspector leaves that entry out of the device count, the per-device message counts and the message-rate alerts.

**Mesh Quality** — Average LQI (Link Quality Indicator), min/max, weak neighbors (LQI < 150), stale neighbors (age ≥ 7 rounds).

**Neighbor Detail table** — Short ID, LQI (color-coded), age (stale badge at age 7), In Cost, Out Cost.

**Zigbee–WiFi Spectrum Chart**: the 2.4 GHz Zigbee and WiFi channels on one frequency axis. Green marks the recommended pairing: Zigbee 15, 20 or 25 with WiFi 1, 6 or 11, which do not overlap. WiFi channels that overlap the hub's Zigbee channel are hatched orange. The hub cannot see WiFi, so this is a guide for choosing the router's channel, not a measurement. The chart fills the full container width and re-renders on browser resize.

**Live channel scan** (`/hub/zigbeeChannelScanJson`): click **Run channel scan** to perform a real Zigbee scan (~15–30 s, briefly impacts Zigbee join activity). The scan finds other Zigbee networks (PANs) nearby and draws each as a bar at its channel, with height proportional to RSSI. The hub's own network also answers the scan; it is matched by PAN ID and left out of the chart and the counts. Tooltip on hover shows PAN ID, RSSI, LQI. Scan results are cached in app state so subsequent page loads display the last-known scan without re-running it.

Only networks on the hub's own channel share its airtime, so only those bars are colored by strength (red > -50 dBm, orange -50 to -70, yellow < -70); networks on other channels are drawn in slate. Below the chart:
- the hub's channel, with a ✔ when it is one of the recommended channels
- the WiFi channels that overlap it
- other networks on the hub's channel, labelled Strong, Medium or Weak by the strongest RSSI, or ✔ when there are none
- **Other channels in use:** each other channel with networks, their count and strongest RSSI

### Z-Wave

- Radio status (enabled, healthy, firmware version, region, node count)
- **Z/IP Gateway Version** (`/hub/advanced/zipgatewayVersion`) on the Z/IP stack, or **Z-Wave JS Version** on the Z-Wave JS stack
- Firmware update alert if a radio firmware upgrade is available
- Compatible with both the legacy Z/IP stack and the Z-Wave JS stack

**Ghost Nodes** — Z-Wave radio nodes with no associated Hubitat device ID (the device was deleted without Z-Wave exclusion). These are safe to force-remove from the radio. **Failed Nodes** — nodes that have a Hubitat device but are in FAILED state, or have no route and an unknown name. Try a battery swap or moving the device closer to the hub before excluding. Each node shows the signals that flagged it: `no device`, `FAILED`, `no route`, `unknown name`.

**Problem Nodes** — Nodes with state ≠ OK, or, on Z/IP, a failure rate above 1%. **Failed messages** is the number in the PER column of Settings → Z-Wave Details: messages to the node that were never delivered. Msgs counts delivered ones, so the failure rate is failed ÷ (Msgs + failed), shown as e.g. "Failed 10 of 132 (7.6%)". The hub updates the count only when **Refresh Z-Wave statistics** is pressed on that page, and resets it at every reboot. On Z-Wave JS the hub's PER is not a count of failed messages: a node with one dropped message showed its total traffic (commands sent plus received), so Hub Inspector does not show it, and only the state counts there.

**Mesh Quality table** columns: Device, Node, Security (S0/S2/None — S0 on non-lock devices is flagged), RTT (ms), RSSI (dBm), Failed messages (count, with the failure rate on Z/IP), Neighbors, Route, Route Changes, Msgs, Msgs/Min, Driver (Built-in/User), State. Route Changes shows `—` when the hub reports no route-change count — expected for Z-Wave Long Range nodes (star topology, no mesh routing) and for nodes with no accumulated traffic yet; such nodes are excluded from the mesh-wide route-change total rather than counted as zero.

**Device firmware updates** (Z-Wave JS hubs on firmware 2.5.1.138 or later, the release that added the Z-Wave JS firmware database) — **Check for firmware updates** asks the hub's Z-Wave firmware updater, once per node, which versions the Z-Wave JS firmware service offers. It runs only when pressed, because each check makes the hub query an online service, and it works only on the hub's local network while signed in to the hub. The table lists, per node: the newest version that is not a downgrade (with its channel when not stable, and how many more newer ones there are), how many older versions are offered, the node's hardware version when a newer version exists, and the changelog. The service matches a device on its manufacturer, product and current firmware version, not its hardware version, so it can offer a version made for another hardware revision: read the changelog before updating. Hub Inspector only reads the offers; updates run from the hub's Z-Wave Details page.

**Message Counts table** — Devices ranked by message volume, with messages/minute color-coded against the chatty device threshold.

**S0 Security flag** — Devices paired with S0 security that are not locks or garage doors are highlighted. S0 generates ~3× the mesh traffic of S2; re-pairing with S2 improves mesh performance.

#### Z-Wave JS Controller (Z-Wave JS hubs only)

Renders only when the Z-Wave JS stack is detected (via `/hub/zwave2/status`). Sources data from `/hub/zwave2/getControllerState`:

- Controller firmware, SDK version, Home ID, own node ID, Primary / SUC / SIS-present flags, Long Range support
- "Rebuilding routes" warning when active
- **Statistics chips:** TX, RX, dropped TX/RX, CAN, NAK, timeout ACK/Callback/Response — non-zero error counters are colored warn
- **Background RSSI** per channel (channel0–3): current dBm with average in parentheses, colored by quietness (lower RSSI = quieter, better)

After a switch from legacy Z-Wave, a hub can return no controller state (the endpoint answers `null`) until its next reboot, with Z-Wave working normally. The card then shows an info note suggesting a hub reboot.

#### Z-Wave Topology

Which nodes hear each other directly, from the Z-Wave controller's neighbour tables (`/hub/zwaveTopology`). Each row is that node's own neighbour list. A square is solid when both nodes list each other, outlined when only one does, and grey when neither does. A dot marks a relay link: a link of a current route that goes through at least one repeater. A direct route's link gets no dot. A route's link can join two nodes that neither neighbour list names, since the hub reports routes and neighbour lists separately; the hover card says so when it happens. Hover or tap a square for the pair and the row node's route to the hub: each hop, the route's speed, LWR RSSI (dB on the legacy stack, dBm on Z-Wave JS), failed messages, RTT, neighbour count, how many nodes repeat through it, and warnings (2+ repeaters, the 9.6 kbps fallback rate, failed messages, few neighbours). The route's squares are outlined on the matrix while the card is open.

Tiles above the matrix count the nodes that reach the hub directly, the longest route, the nodes at 9.6 kbps and the busiest repeater. **Routes**, collapsed under the matrix, lists every node's route, worst first. Large meshes get smaller squares and scroll, with names pinned. The card is hidden when no Z-Wave nodes are paired.

On the legacy stack, FLiRS door locks report as listening, so they don't get the battery tag.

### Matter

Enabled / installed flags, network state, fabric ID, device count, and per-interface listener IP addresses. When Matter devices are present, a collapsible **Matter Devices** table lists each with Name (linked to its Hubitat device), Node ID (hex), DNI, Manufacturer, Model, Online status, and IPv6 address.

**Scan Matter fabrics** shows which Matter networks (fabrics) each Matter device is on. A device paired to several controllers (this hub, another hub, Apple Home, Google Home) is on one fabric per controller, and announces itself on the network once per fabric. The scan reads those announcements with the hub's mDNS search; the first scan after the hub starts takes up to 30 s, later ones about a second.

- **Fabrics by Device**: per device, the fabrics it announces, Thread or Wi-Fi/Ethernet (inferred from its host name, Thread timing keys or IPv4 address; hover for which), whether a pairing window is open (Wi-Fi devices only; Thread devices don't announce it), and a status:
  - *Online on this hub's fabric*.
  - *Offline in Matter Details, but advertising on this hub's fabric*: the device is reachable; the hub has no session with it.
  - *Online on this hub's fabric; the device is not announcing itself*: some devices stop announcing while they keep their session with the hub. Not a fault. An online device is always listed on this hub's fabric, because the hub's session with it exists only there; its other fabrics stay unknown until it announces them.
  - *Not seen on this hub's fabric; seen on …*: the device left this hub's fabric (for example after a reset) but is still on the others. Hub Inspector remembers each device's network host from earlier scans to recognise it.
  - *… has a device with the same node id*: what a hub migration that did not bring the Matter network looks like: the devices still announce the old hub's fabric with the node ids this hub knows.
  - *Not seen by the hub's mDNS search*. A device that lost power and came back can stay missing from the search until the hub restarts, so this is not proof that the device is off.
- **Fabrics Seen**: every fabric on the network, with how many of this hub's devices are on it. A device does not tell the hub who its other controllers are, so name each fabric once (**Save**); names are kept by the app. **Hosts with a record on it** helps: it lists the Hubitat hubs, Home Assistant servers and Apple devices that have their own record on the fabric, so are members of it. Membership is not control: a HomePod on a fabric is usually Apple Home's controller, but a hub's Matter bridge added to Apple Home is a member of Apple's fabric too. Cloud and phone-app controllers (Google, Alexa, vendor apps, Apple's second fabric for iCloud Keychain) have no record on the network.
- A warning lists Matter devices the hub has but its Matter controller does not (absent from Matter Details).
- **Thread Border Routers**: the border routers announcing on the network (`_meshcop._udp`), with vendor, model and Thread network name. Thread Matter devices are reached, and paired, only through one, so a warning shows when none is found; another notes when the border routers announce more than one Thread network, as each Thread device is reachable only through its own network's routers.
- A warning lists nodes announcing on this hub's fabric that match no device in Matter Details: a pairing that did not finish, or a device removed from the hub without being reset. Such a device can refuse to pair into this hub again until this hub is removed from it. Only nodes that announce themselves can be found this way.

### Hub Mesh

Enabled status, shared/linked device and variable counts. A collapsible peer-hub table (**Linked Hubs**) lists each peer's name, IP, online status, and shared device/variable counts. On firmware 2.5.3 and later it also shows each peer's model and firmware, marks firmware that differs from this hub's, and shows whether Hub Mesh is on at that hub (**Hub Mesh There**), all read from the hub's own mDNS announcement. The Copy for Forum text includes the same three columns. A second collapsible, filterable **Shared / Linked Resources** table unifies the actual shared and linked resources with Kind (Device/Variable), Direction (Shared/Linked), Name, Peer hub, Type, and the apps using each.

### mDNS Discovery

Lists devices visible to the hub via mDNS / Bonjour / Avahi (`/hub/mdnsDevices/json`). Sortable + filterable table with Service (e.g. `airplay._tcp`, `hap._tcp`, `lutron._tcp`), Name, IP (clickable HTTP link), Port, MAC, Server, Model (with the firmware for a Hubitat hub), Last Updated. Useful for confirming HomeKit/AirPlay/Lutron/Chromecast devices are reachable.

---

## Health Tab

**Alerts** — All active platform and calculated alerts plus messages from `/hub/messages` (info-severity, blue). Shows a green checkmark when there are none.

**Troubleshooting Center** (firmware 2.5.3 and later) — The findings from the hub's own Troubleshooting Center page (`/hub/reliability`): devices that went silent, low batteries, offline devices, weak Zigbee links, nearby Zigbee networks, Zigbee traffic, rules with no trigger, and apps that still hold a deleted device. For an app holding a deleted device, the row lists each input and the device it held, by name and id; with name obfuscation on, the device name is replaced by its alias. The card shows the number of critical and warning findings, how many devices the hub monitors, a count for each kind of finding, and up to 10 findings, critical first, with links to the device or app page. Each finding also links to the part of Hub Inspector that shows more about it, such as the Devices list, Radio Capture, the Network tab or Performance, with the filter filled in; a Radio Capture link never starts a capture. It also links to the hub's page, where you can snooze a finding or exclude a device. Hub Inspector reads the findings and changes nothing. The hub runs a scan for each read, so Hub Inspector reuses a result for 5 minutes. The ⓘ next to a finding's kind shows the hub's own explanation and recommendations for it. These findings are not counted in Alerts or the browser tab icon. The Copy for Forum text adds one line with the counts, and no names. The hub rates batteries below 20% as a warning and below 10% as critical, so its battery findings can differ from the Devices tab, which flags 20% and below. On earlier firmware the card does not appear and Hub Inspector sends no request.

**System Resources** — Free OS memory, CPU load (5-min avg), **Processors** (count, from `/hub/cpuInfo`), **Load Avg (1m)** (from `/hub/cpuInfo`), **Hub Load Threshold** (% from `/hub/advanced/getExcessiveLoadThreshold` — the level Hubitat itself considers "excessive"), Java heap usage (total/free/direct), temperature (°C and °F), and database size. Free memory, CPU load and temperature each get a bar showing the current reading against the range since the last restart and the warning and critical thresholds; temperature also lists its 30-day range. The other readings share one line, with the database size's 30-day range. Values are color-coded against configured thresholds. The card header shows when these values were read; **Refresh** reads them again. Nothing refreshes in the background.

**Resource History** — Time-series chart of free OS memory, CPU load and hub temperature since the last hub restart, each on its own axis. Horizontal reference lines mark the warning and critical memory thresholds. Hover for the values at any point; drag to zoom. The app samples temperature every 5 minutes and keeps hourly min/average/max summaries, along with the database size, for 30 days in File Manager (`hub_diagnostics_hourly.json`), so the temperature line fills in with hourly averages after a code update. Re-renders on browser resize.

**Database & Storage** — State compression status, max events per device, max event age (days), max state age (days). A separate **File Manager** sub-section shows the total number of files stored in the hub's File Manager, total bytes used, and free storage space.

**Backups** (`/hub2/localBackups` + `/hub2/cloudBackups`) — Local backup count + latest backup timestamp + age in days (orange-warn when > 2 days, red-crit when 0 backups). Cloud backups for this hub plus an expandable list of cloud backups for other hubs on the same Hubitat account. Cloud backup and restore entitlement flags.

**Hub Events** — The hub's most recent events (up to 25), with date, event and description, such as restarts, firmware updates and device joins.

---

## Performance Tab

### Compare Performance (top card)

The **Compare Performance** card sits at the top of the tab and acts as a mode switch for all cards below. Select a baseline (hub startup or any saved checkpoint) and a comparison point (now or any checkpoint), then click **Compare**. While a comparison is active, all runtime and resource cards switch from showing current values to showing deltas since the baseline.

Directly below it, the **Perf Checkpoints** list (collapsed by default) shows all saved checkpoints with timestamps; individual checkpoints can be deleted.

### Current Runtime Statistics

When no comparison is active, these cards show current values:

**Runtime** — Hub uptime, device runtime %, app runtime %.

**Resources (Delta)** — Shown only while a comparison is active: the change in free OS memory, CPU load, temperature and database size over the compared interval. Live readings are on the Dashboard and Health tabs.

**Load Breakdown** — One stacked bar each for app CPU by app type, device CPU by device type, radio messages by device (Zigbee and Z-Wave together) and cloud calls by app. Each shows the top 10 contributors and Other, with each one's share of the total; hover a segment for its value. In the legend, a device or app opens its page, and an app type or device type filters the runtime table below to it. While the runtime stats are still loading, the two CPU bars show as loading and fill in when they arrive. Before firmware 2.5.2.129 the cloud-call bar uses the runtime stats' per-app counts, which leave out calls to deleted apps. In a comparison the bars cover the interval, except cloud calls on 2.5.2.129+, which count since startup.

**App Runtime Detail** — Sortable table of every app with: type (the top-level parent app, as grouped in the Load Breakdown), source badge (Platform/Community/Built-in), total execution time (ms), % busy, execution count, average time per call, state size, hub actions and cloud calls. Type the parent app's name in the filter to list only its apps.

**Device Runtime Detail** — The same for devices, with the driver as the type and no cloud calls column, since devices don't receive cloud calls.

**Radio Message Counts** — Per-device message counts and msgs/min for Z-Wave and Zigbee, and the Zigbee messages sent by the hub (for a comparison, over the interval). Devices exceeding the chatty device threshold are highlighted with a critical alert banner; devices in the warn band (60% of threshold) show a warning banner.

**Cloud Calls** (firmware 2.5.2.129+, `/logs/cloudCalls/json`) — Inbound cloud-relay requests per hour, with this hour's count, the last 24 hours, and a per-app table. Calls to an app ID that no longer exists are listed as **Deleted** and raise a warning alert while they continue: a device, app or service still uses that app's cloud URL. The hub's counts reset at reboot, so each completed hour's per-app counts are also kept for 30 days in `hub_diagnostics_hourly.json`; hours the app could not record (hub down, or the hour ended before a reboot was rolled up) show hatched.

### Performance Checkpoints

A checkpoint captures a point-in-time snapshot of runtime statistics, resources, radio message counts, hub temperature, and database size. It also records the min, average and max of free memory, CPU load and temperature since the previous checkpoint. Use checkpoints to compare performance before and after changes (new app, added devices, firmware update, etc.).

- **Take Perf Checkpoint** — manually capture the current state
- **Auto-checkpoints** — optionally schedule automatic captures (5m–24h intervals, up to 50 retained)

---

## Snapshots Tab

A configuration snapshot captures the state of devices, apps, network configuration, hub metadata, and file storage at a point in time. Snapshots are used to detect configuration drift — what changed between two points in time.

**Taking a snapshot** — Click **Take Config Snapshot**, or enable auto-snapshots on a schedule (interval 1–30 days, up to 50 retained).

**Snapshot table** — Lists all saved snapshots with timestamp, firmware version, device count, app count, and free memory. Click a timestamp to view that snapshot; the trash button deletes it.

**Viewing a snapshot** — Shows a full breakdown at the time of capture: device counts by status, connection types, integrations, full device list, app counts, app type list, user app instances (with disabled status), parent/child hierarchy, network configuration summary (Zigbee channel, Z-Wave region, Hub Mesh peers, Matter status), file manager stats, backup counts, security settings (limited access, allowed subnets, DNS fallback, cloud controller), NTP server, hub load threshold, and code inventory (bundles, libraries, hub variable names + types).

**Snapshot diff (Compare)** — Select an older and a newer snapshot (or choose **Now** to capture a new one on the spot) and click **Compare**. After comparing with Now, the snapshot list and dropdowns refresh in place while the diff remains visible. The diff shows:

- Firmware version changes
- Devices added, removed, or changed (connection type, integration, status)
- Connection type count deltas
- Integration count deltas
- Apps added, removed, or toggled enabled/disabled
- Network configuration changes (Zigbee channel, Z-Wave region, Hub Mesh peers added/removed, Matter enabled/disabled, NTP server, load threshold)
- Security changes (limited access on/off, allowed addresses, allowed subnets, DNS fallback, cloud controller)
- File Manager changes (file count, free space)
- Backup count changes (local and cloud)
- Code inventory changes (bundles added/removed, libraries added/removed/version-changed, hub variables added/removed/type-changed)

Changes are color-coded: green for additions/improvements, red for removals/degradations, yellow for modifications.

---

## Radio Capture Tab

Live capture of radio traffic from the hub's internal log sockets, intended for mesh troubleshooting. **Zigbee** capture (via `ws://${hub_ip}/zigbeeLogsocket`) is fully featured. A **Z-Wave** sub-tab (via `ws://${hub_ip}/zwaveLogsocket`) provides capture, live tail, and download; it auto-detects the active Z-Wave stack and picks a per-stack renderer. On the **Z/IP (legacy)** stack the tail shows the per-message IME radio telemetry — **Time · Node · Device · Dir · RSSI · Seq** (node with hex id, RX/TX direction, and colour-coded per-hop RSSI in dBm). On the **Z-Wave JS** stack the tail parses each frame's envelope — **Time · Source · Direction · Kind · Node/Device · Summary** — from the zwave-js log line, leaving the message text as-is. Node/Device comes from the line's `[Node NNN]` tag, named from the hub's Z-Wave node list (the socket sends no device id). Below the tail, aggregate cards update once a second, on both stacks: **Top talkers** per node over 1 and 5 minutes (received and sent messages); **Received signal** per node, weakest first; and **Transmissions** per node, slowest first: report count, average and longest transmission time, how many went at 9.6 kbit/s or through repeaters, and route changes (Z/IP) or failed transmissions and extra routing attempts (Z-Wave JS). On Z-Wave JS a transmit report names only its callback id, so it is tied to the node whose request carried that id; the socket drops lines, and a report whose request was not received is counted as not matched. Z-Wave JS also gets a **Kind breakdown** of frame types, the **Command classes** received (by the innermost one, so a lock report inside S2 counts as Door Lock) and the **Background noise** the controller measures on each channel every 30 seconds. The recording is full-fidelity raw lines on both stacks. The capture controls, recording cap, pause/stop/clear/download semantics, the single free-text tail filter, and the click-to-expand raw JSON behaviour match the Zigbee sub-tab described below.

A **Matter** sub-tab captures the hub's Matter (CHIP) SDK log. Unlike the Zigbee and Z-Wave sub-tabs — which stream from a WebSocket log socket — Matter has no log socket, so this sub-tab **polls `/hub/matterLogs/json` every 2 s** and dedup-appends new lines to the buffer. Two views: **Structured** parses each CHIP entry into a row grouped by exchange ID, with the Interaction Model op (Report / Read / Write / Subscribe / Invoke / Status / TimedReq), endpoint / cluster / attribute / command, multi-attribute Reports split into one row per attribute, and rows linked back to the matching Hubitat device; **Raw** shows the colored log tail. Filter by **Component**, by **Op**, or by free-text substring. The capture controls (Start / Pause / Stop / Download / Copy to Clipboard / Clear buffer), the recording cap (10 / 50 / 200 MB), and the buffered/dropped counters mirror the Zigbee sub-tab; an added **Rotations** counter tracks polls where the dedup anchor wasn't found (≥ 2 h between polls). Below the tail, breakdown cards summarise the last 5 minutes: **Op breakdown**, **Cluster breakdown**, and **Top talkers** by device (frames with no extractable peer node are reported as an unattributed count). The Aggregates header shows an **error / warning count** for the window, and when any are present an **Errors & Warnings** card lists the distinct messages (severity, CHIP component, text, count) — the log doesn't name the device, so cross-reference the node against the Matter device list. CHIP logs carry no radio metrics, so there is no signal-quality card. **Problems in the Matter log** explains problems found in the captured lines, including the backlog the first poll reads, with the log line each comes from; repeats of one problem for one node show as a count. Pairing: a wrong setup code (the device closes its window after 20 wrong tries), a device with no free controller slot (AddNOC status 5, *TableFull*), a device already on this hub's fabric (status 9, *FabricConflict*), and other refused certificates by their status name. Connection: a device that stopped reporting (subscription liveness timeout) and has not reconnected within 5 minutes, one that stopped reporting 3 times or more in an hour even if it reconnected each time, three or more devices that stopped reporting within a minute (shown once, as one network event such as a border router or access point restarting), one the hub cannot find on the network, and a reconnect the hub has put off for a minute or more (the device shows offline until then). Each names the device when the node belongs to one of this hub's Matter devices.

**Matter Device Health** rates each Matter device from everything captured so far (**Analyse the capture**): *OK*, *Warning* or *Broken*, with the findings behind it. Broken: reports arrive under a subscription the hub no longer has, or the hub's secure session to the device went dead and did not come back. Warning: the same message received 5 times or more (lost acknowledgements), the subscription set up 3 times or more, most reports carrying no data at a short interval (battery devices with long intervals are exempt), or no update for more than twice the interval the device agreed to, measured from the log's timestamps. When three or more devices go quiet together, a banner points at the network or a Thread border router instead of the devices. A longer capture gives a fairer reading: a minute shows little.

**Capture controls** — in order: Start capture, Pause capture, Stop capture, Download, Copy to Clipboard, Clear buffer.

- **Start capture** opens a WebSocket to the hub's `/zigbeeLogsocket` endpoint directly from your browser. Each click begins a fresh capture — any prior buffer is discarded, so Download first if you want to keep it. All frames are buffered client-side; the hub does not relay or transform anything. Closing the browser tab ends the capture and discards the buffer.
- **Pause capture** toggles ingest. While paused, incoming frames are dropped and the frame-rate counter falls to zero; click again to resume. The recording buffer is preserved across pause.
- **Stop capture** closes the socket but keeps the recording buffer, so Download remains useful afterwards.
- **Download** is enabled as soon as the buffer has any frames (running or stopped). It saves the recording as a JSON-lines file (`zigbee-capture-<hub>-<timestamp>.jsonl`). The first line is a `#`-prefixed JSON metadata header that downstream tools can skip.
- **Copy to Clipboard** puts the same text as Download on the clipboard, for pasting into a forum post or a chat. It is enabled whenever Download is. A buffer over 10 MB shows *Too large, use Download* instead, because a copy that size blocks the page while the browser copies it.
- **Clear buffer** empties the recording buffer without disconnecting.
- **Recording cap** selects the recording buffer's byte cap (10 / 50 / 200 MB). When the buffer is full, oldest frames are dropped and the "Dropped: N" counter advances so you know the capture is no longer complete from `t0`.

**Live tail** shows every captured frame (newest first) inside a scrollable, fixed-height panel — the visible area is bounded but the buffer is not, so older frames are reachable by scrolling. Columns are **Time · Name · DNI · EP · LQI · RSSI · Cluster · Command · Decoded**. The **EP** column shows the source endpoint. The **DNI** column renders the 16-bit short address as `0xHHHH`; the **Name** column links to that device's edit page on the hub when the frame carries a Hubitat device id. The **Command** column decodes the ZCL command to a friendly name (e.g. `Report Attributes (0x0A)`, `On (0x01)`) and folds in a direction arrow — `←hub` for device→hub frames, `→dev` for hub→device; a `(mfr)` marker flags manufacturer-specific frames (whose command id is read at the correct offset). The **Decoded** column shows the human-readable payload: reported/read attributes as `Name=value` (e.g. `OnOff=true`, `MeasuredValue=2348`) and Default Responses as `Command→STATUS`; hover the cell for the full form with attribute ids and ZCL data types. Values are shown raw (no unit scaling). Click any row to expand a decoded breakdown — frame-control flags (global/cluster-specific, direction, manufacturer-specific, default-response-disabled), the command, and the attribute/response detail — above the pretty-printed raw JSON (which carries the raw payload bytes); click again to collapse.

**Filter** — a single box (like the table filter used elsewhere in the SPA) substring-matches, case-insensitively, against everything the row shows: name, DNI, cluster, command (decoded name + direction), decoded value, LQI, and RSSI. Space-separated terms must all match, so `kitchen onoff` or `0402 report` narrow progressively. It applies only to the live tail view — the recording buffer is always full-fidelity.

**Aggregates** are derived live from the recording buffer at 1 Hz:

- **Top talkers** in 1-min and 5-min trailing windows. Device names link to their edit page when known.
- **Cluster breakdown** for the last 5 min.
- **Signal quality** for the last 5 min — per-device last-hop **LQI** and **RSSI** (min / avg / max + sample count) in two tables, sorted weakest-first so devices with poor links surface at the top. Device names link to their edit page when known.
- **OTA progress** per device when cluster `0x0019` traffic is present — manufacturer code, frame count, block-request count, last command, last seen. Device names link to their edit page when known.

When the recording buffer rolls past a window (high traffic + small cap), the affected aggregate shows a "Window truncated to last N s of buffer" warning so the metric isn't silently misreported.

---

## Device Usage Audit

Generates a one-time, per-device cross-reference report covering:

- **Unreferenced devices** — no apps subscribe to them, no dashboards display them, no parent integration manages them; cleanup candidates.
- **Mesh orphans** — Hubitat reports `orphan: true` (radio/network state).
- **Manually-tuned devices** — devices with non-default `spammyThreshold`, `maxStates`, or `maxEvents` values. The audit detects the fleet's mode value for each setting and highlights divergent devices in bold.
- **Critical devices** — top 20 by combined apps + dashboards reference count.
- **Devices by Room** — devices grouped by their assigned room, child devices included. Surfaces empty rooms (cleanup targets) and high-density rooms (split candidates). Devices not assigned anywhere are listed under "Unassigned".
- **Z-Wave JS Mesh Health** (Z-Wave JS hubs only) — per-Z-Wave-device row from `/hub/zwave2/getNodeState?node=N`: state, status, interview stage, RTT, RSSI, TX/RX command counts, last-seen timestamp.
- **Hub Mesh Linked Devices** — for each device this hub consumes from another hub via Hub Mesh, source hub + source device ID + status from `/hubMesh/localLinkedDevice/<id>`.
- **Apps → devices** and **Dashboards → devices reverse indices** — disabled app subscribers are rendered with strikethrough so "ghost references" stand out.
- **Device hardware and firmware** — every device's hardware identity: protocol, manufacturer, model, and firmware revision, parsed from each device's pairing-time data values (no extra hub calls — it rides on the scan the audit already runs). Sortable and filterable, with **Download CSV** / **Copy CSV** export for documentation or firmware tracking. Z-Wave manufacturer/model appear as hex IDs (shown verbatim); virtual and cloud devices have blank cells.
- **Per-device detail table** with all subscribers as clickable links. The **Label (Name)** column shows each device's display name — its label, or the device name when unlabeled. Type cells link to `/driver/editor/<id>` for community drivers.

### How it works

The scan crawls every device via `/device/fullJson/{id}` — one call per device, throttled to the Hubitat platform's 8-concurrent-async-call cap. On a 350-device hub this takes ~30–60 s. After the main scan it adds room assignments, Z-Wave JS per-node detail (on JS hubs), and Hub Mesh linked-device detail. The result is held in memory (the single most recent audit) and rendered live in the browser when you open the **View report** link — it is **not** written to a file and does not survive a hub restart. Re-run the audit to regenerate it.

### Trigger

**Devices tab → Device Audit card → Generate Device Audit**. Progress is polled live; the "View report" link appears on completion and opens the report rendered from the latest in-memory result.

### Limitations

- The scan is one-shot; subscriptions can change between audits. Re-run for fresh data.
- A single device fetch failure ratio above 10 % marks the scan as `error` instead of `done` (a partial result is still retained in memory).

---

## Settings Tab

Most settings are accessible from the Hubitat admin UI under **Apps → Hub Inspector → Settings**. Four settings are available only through the dashboard's Settings tab and are not shown in the Hubitat admin UI: **Obfuscate device/app names in the dashboard**, **Obfuscate device/app names in the AI/forum export** and **Include IP addresses, DNS servers, the WiFi name and the Matter fabric in the AI/forum export** (Privacy section), and **Clear Enrichment Cache** (Maintenance section).

### Config Snapshot Scheduling
- Enable automatic snapshots: on/off
- Interval: 1–30 days in the app settings (default 1); the dashboard offers 1, 2, 7 or 14 days
- Max snapshots to retain: 1–50 (default 10; oldest are pruned when the limit is reached)
- On-demand trigger switch (optional): pick a switch; turning it ON captures a snapshot immediately

### Perf Checkpoint Scheduling
- Enable automatic checkpoints: on/off
- Interval: 5m / 15m / 30m / 1h / 6h / 12h / 24h
- Max checkpoints to retain: 1–50 (default 10)
- On-demand trigger switch (optional): pick a switch; turning it ON records a checkpoint immediately

### Device Monitoring
| Setting | Default | Range | Effect |
|---|---|---|---|
| Inactivity threshold (days) | 7 | 1–90 | Devices with no activity beyond this period are marked Inactive |
| Low battery alert (%) | 20 | 1–50 | Devices at or below this level appear in the Low Battery Alerts card |
| Chatty device threshold (msgs/min) | 10 | 1–1000 | Devices exceeding this rate trigger a critical alert on the Performance tab and in forum exports |

### Alert Thresholds

These thresholds control when resource metrics turn orange (warning) or red (critical) across the Dashboard, Health, and Performance tabs. The defaults are generic starting points. Free memory and temperature vary from hub to hub: a C-7 often runs with 100–200 MB free while a C-8 Pro has several times that, and a hub's temperature depends mostly on where it sits. **Show observed ranges** on the dashboard's Settings tab lists min, median and max for each reading since the last restart, over the last 30 days (temperature), across stored checkpoints, and across stored snapshots, next to the current thresholds. Set the warnings just outside the hub's normal range. CPU load is a load average, so 4.0 means all four cores are busy. The temperature defaults sit below the throttle points in Amlogic's reference Linux kernel for the A113X (70 °C to start throttling, 80 °C held); Hubitat does not publish its own limits.

| Setting | Default | Range |
|---|---|---|
| Free memory warning (MB) | 100 (200 on a C-8 Pro) | 10–2000 |
| Free memory critical (MB) | 75 | 10–2000 |
| CPU load average warning | 4.0 | 0.1–32 |
| CPU load average critical | 8.0 | 0.1–32 |
| Hub temperature warning (°C) | 65 | 20–100 (68–212 on °F hubs) |
| Hub temperature critical (°C) | 80 | 20–100 (68–212 on °F hubs) |

Changes take effect immediately in the dashboard without a page reload.

### Logging
- **Info logging** — On by default.
- **Debug logging** — Enables verbose logging in the Hubitat Logs page. Useful for troubleshooting; leave off during normal use.
- **Trace logging** — Shown in the app settings when debug logging is on.

Debug and trace logging switch off after 30 minutes.

### Privacy
- **Obfuscate device/app names in the dashboard** — Off by default. Replaces every device, app and file name throughout the dashboard with a stable adjective-noun alias (for example `amber-otter`). The same name always gets the same alias on a given hub, so a screenshot and a forum post still line up. Aliases are mixed with a random value generated on each install, so they can't be worked out from guessed names. The CSV export keeps real names, since it is for local use.
- **Obfuscate device/app names in the AI/forum export** — On by default. Replaces device, app and hub names in the forum export with the same aliases, including names inside alert text.
- **Include IP addresses, DNS servers, the WiFi name and the Matter fabric in the AI/forum export** — Off by default. See [AI and Forum Export](#ai-and-forum-export).

### Maintenance
- **Clear Enrichment Cache** — Clears the cached per-device classification data (controller type, parent app). The next analysis re-fetches this from the hub. Use this if device classifications appear stale after adding or re-pairing devices.

---

## AI and Forum Export

The export generates a concise Markdown summary of the hub to paste into a community forum post when seeking help, or into an AI chat to ask what a finding means.

**Access:** Dashboard tab → **Copy for AI or Forum**. This opens a dialog with the Markdown text pre-selected. Press Ctrl+C (or Cmd+C) and close.

**Contents of the export:**

- System basics: model, firmware, uptime, connection type, CPU, memory, temperature, database size, local and cloud backups, File Manager use
- Network access settings: Limited Access (on/off and number of entries), extra allowed subnets (count), DNS Fallback, local hostname redirect, Hubitat Cloud, NTP server (set or not), radio health
- Active alerts (all severities)
- Device inventory: counts by status, connection type, and integration; low battery and inactive devices
- App inventory: counts by source; installed user app types; built-in apps as one count; user code (app types, drivers, bundles, libraries, hub variables)
- Z-Wave: health, ghost nodes, problem nodes, S0 flag, mesh quality stats, and a node table (on a mesh of more than 10 nodes, the 10 with the highest failure rate, or the most failed messages on Z-Wave JS). Node lists stop at 15 entries.
- Zigbee: health, channel, LQI stats, weak/stale neighbors
- Hub Mesh and Matter status
- Performance: device and app runtime, top devices and apps by CPU, top talkers. The device tables give each device's driver next to its name

**Obfuscation:** The export replaces device, app and hub names with stable aliases unless "Obfuscate device/app names in the AI/forum export" is turned off. Enable "Obfuscate device/app names in the dashboard" in Settings to use the same aliases across the dashboard, for screenshots.

**Network details:** By default the export leaves out the hub's IP address, gateway and DNS server addresses, the WiFi network name, the NTP server, Hub Mesh peer addresses and the Matter fabric ID, and shows what kind of value each is instead (for example "private range (hidden)", "2 servers (hidden)"). Home-network addresses inside alert text become `<IP>`. Turn on "Include IP addresses, DNS servers, the WiFi name and the Matter fabric in the AI/forum export" in Settings to include them. Limited Access entries and allowed subnets are never listed, only counted.

---

## Alerts & Warnings Reference

Severity levels: **Critical** (red), **Warning** (orange), **Info** (blue), **OK** (green).

The Dashboard *Platform Alerts* and Health *Alerts* lists share one roll-up: System Resource Alerts, Platform Alerts, Hub Messages, Ethernet + WiFi, mDNS/Bonjour periodic restart, cloud calls to a deleted app, the Z-Wave ghost / failed / problem-node counts, Z-Wave radio-firmware-update, hub-firmware-update, and app-update status. The remaining entries below — Matter reboot, the per-mesh quality metrics (mesh failure rate, Avg RSSI, S0 overhead, Zigbee LQI), and the device-inventory alerts (low battery, stale devices, chatty devices) — are surfaced on their own tabs and do **not** affect the *Alerts* count. The Performance tab's chatty-device banner is a separate, browser-computed metric (per-device messages/min vs the chatty-device threshold) and is distinct from the hub's *Spammy Devices Detected* flag; only the hub flag feeds the roll-up.

### Hub Messages
| Alert | Source | Severity |
|---|---|---|
| Hub messages from `/hub/messages` | Hubitat platform admin notifications | Info |

### System Resource Alerts
*Thresholds are configurable in Settings → Alert Thresholds.*

| Alert | Condition | Default Threshold | Severity |
|---|---|---|---|
| OS Memory Critical | Free memory < critMemMb | 75 MB | Critical |
| OS Memory Warning | Free memory < warnMemMb | 100 MB (200 on a C-8 Pro) | Warning |
| CPU Load Critical | 5-min avg > critCpuLoad | 8.0 | Critical |
| CPU Load Warning | 5-min avg > warnCpuLoad | 4.0 | Warning |
| Temperature Critical | Hub temp > critTempC | 80 °C | Critical |
| Temperature Warning | Hub temp > warnTempC | 65 °C | Warning |

### Platform Alerts (binary flags from the hub — no configurable threshold)

| Alert | Severity |
|---|---|
| Hub Load Elevated | Warning |
| Hub Load Severe | Critical |
| Hub High Load | Warning |
| Hub Low Memory | Warning |
| Z-Wave Radio Crashed | Critical |
| Z-Wave Migration Failed | Warning |
| Z-Wave Offline | Critical |
| Zigbee Offline | Critical |
| Cloud Disconnected | Warning |
| Database Growing Large | Warning |
| Database Large | Warning |
| Database Very Large | Critical |
| Spammy Devices Detected (hub-detected) | Warning |
| Local Backup Failed | Warning |
| Cloud Backup Failed | Warning |
| Weak Zigbee Channel (hub-detected) | Warning |
| Platform Update Available | Warning |

### Network Alerts (hardcoded)

| Alert | Condition | Severity |
|---|---|---|
| Ethernet + WiFi both active | Both interfaces enabled | Warning |
| Z-Wave radio firmware update available | Hub flag | Warning |
| Matter reboot required | Hub flag | Warning |
| mDNS/Bonjour periodic restart enabled | Hub setting | Warning |
| Cloud calls to a deleted app | Calls this hour or last to an app ID that no longer exists (firmware 2.5.2.129+) | Warning |

### Z-Wave Mesh Alerts (hardcoded)

| Alert | Condition | Threshold | Severity |
|---|---|---|---|
| Ghost Nodes | No associated Hubitat device ID (orphaned in the radio) | — | Critical |
| Failed Nodes | Has a Hubitat device but the radio reports it FAILED, or it has no route and an unknown name | — | Warning |
| Problem Nodes | State ≠ OK, or (Z/IP) failure rate = failed ÷ (Msgs + failed) > 1% | 1% of messages | Warning |
| Mesh failure rate Critical | (Z/IP) total failed ÷ (total Msgs + total failed) > 1% | 1% | Critical |
| Mesh failure rate Warning | (Z/IP) total failed ÷ (total Msgs + total failed) > 0% | 0% | Warning |
| Avg RSSI Critical | Mesh average RSSI < −80 dBm | −80 dBm | Critical |
| Avg RSSI Warning | Mesh average RSSI < −60 dBm | −60 dBm | Warning |
| S0 Security Overhead | S0 on non-lock/non-garage device | device type | Warning |

### Zigbee Mesh Alerts (hardcoded)

| Alert | Condition | Threshold | Severity |
|---|---|---|---|
| Avg LQI Critical | Average LQI < 150 | 150 | Critical |
| Avg LQI Warning | Average LQI < 200 | 200 | Warning |
| Weak Neighbors | Any neighbor LQI < 150 | 150 | Critical |
| Stale Neighbors | Any neighbor age ≥ 7 rounds | 7 | Warning |
| Channel Not Recommended | Channel not in {15, 20, 25} | fixed list | Warning |

### Device Alerts

| Alert | Condition | Default Threshold | Configurable | Severity |
|---|---|---|---|---|
| Low Battery | Battery ≤ lowBatteryThreshold | 20% | ✅ Settings | Warning |
| Inactive Devices | No activity > inactivityDays | 7 days | ✅ Settings | Warning |
| Stale Devices | No activity > 2 × inactivityDays | 14 days | ✅ base; 2× multiplier hardcoded | Warning |
| Disabled Devices | Device disabled flag | — | ❌ | Critical |

### Performance Alerts

| Alert | Condition | Default Threshold | Configurable | Severity |
|---|---|---|---|---|
| High Message Rate | Device msgs/min ≥ chattyDeviceThreshold | 10/min | ✅ Settings | Critical |
| Elevated Message Rate | Device msgs/min ≥ chattyDeviceThreshold × 0.6 | 6/min | ✅ base; 0.6× multiplier hardcoded | Warning |

---

## REST API

The app exposes a REST API consumed by the dashboard SPA. It is not a stable public contract — routes are added and renamed as the SPA evolves. All endpoints require the OAuth access token, sent as an `Authorization: Bearer` header. Browser navigations such as the dashboard link use the `access_token` query parameter.

Base URL: `http://{hub-ip}/apps/api/{app-id}/`

The canonical list of routes (with HTTP methods and handler names) is the `mappings { }` block in `HubInspector.groovy` (search for `mappings {`). It groups routes into aggregator GETs, app-owned GETs, app-owned mutations, long-running orchestration, and side-effectful network actions.
