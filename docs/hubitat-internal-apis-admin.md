<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat internal APIs: admin and inventory endpoints

Read-only inventory, hub settings, location and hub-variable admin, backups and CSV exports, the Diagnostic Tool on port 8081, code push and publish, File Manager, device discovery, creation, swap, commands and disabling. The index of the internal API notes is [hubitat-internal-apis.md](hubitat-internal-apis.md).

`{hub_ip}` below is a placeholder for the hub's LAN address.

**Sections**

- [Read-only inventory endpoints](#read-only-inventory-endpoints)
- [Hub settings and network test endpoints (write or act)](#hub-settings-and-network-test-endpoints-write-or-act)
- [Hub details and location settings](#hub-details-and-location-settings)
- [Hub variables admin API](#hub-variables-admin-api)
- [Hub CSV endpoints](#hub-csv-endpoints)
- [Hub database backups](#hub-database-backups)
- [Hub UI over HTTPS](#hub-ui-over-https)
- [Process monitor / auto-reboot controls](#process-monitor--auto-reboot-controls)
- [Platform versions and the Diagnostic Tool (port 8081)](#platform-versions-and-the-diagnostic-tool-port-8081)
- [Code push details](#code-push-details)
- [Create new app/driver types](#create-new-appdriver-types)
- [Cross-hub publish](#cross-hub-publish)
- [File Manager files over HTTP](#file-manager-files-over-http)
- [Device discovery](#device-discovery)
  - [Per-device event history](#per-device-event-history)
  - [Device state variables (driver `state`)](#device-state-variables-driver-state)
- [Activity page (2.5.3)](#activity-page-253)
- [Device creation (virtual devices)](#device-creation-virtual-devices)
- [Device swap and replace](#device-swap-and-replace)
- [Run a device command (no Maker API)](#run-a-device-command-no-maker-api)
- [Disable or enable a device](#disable-or-enable-a-device)

## Read-only inventory endpoints


- `GET /hub2/hubData` — hub metadata: `name`, `model`, `version` (firmware), `ipAddress` — no auth required *(probed 2.5.2.135)*.
  - Carries no hub-security setting: `baseModel.userLoggedIn` is **session state** ("this request is authenticated"), not "security is enabled" — it reads `false` on a hub with security off *(probed firmware not recorded, hub security off; community: [thebearmay's Hub Information driver](https://github.com/thebearmay/hubitat/blob/main/hubInfoV3.groovy))*.
  - To read the setting, use the `/logout` probe under [App configuration](hubitat-internal-apis-apps.md#app-configuration-addremove-devices-change-settings) *(inferred: the `/logout` bullet)*.
  - `/hub2/hubData` has no hub UID. `GET /hub/details/json` carries `hubUID` (see [Hub details and location settings](#hub-details-and-location-settings)), and an OAuth app's configuration page shows it in its cloud links *(probed 2.5.2.116, C-8 Pro)*.
- `GET /hub2/userDeviceTypes` — list user drivers (includes `usedBy` with device IDs/names) *(probed 2.5.2.135)*
- `GET /hub2/userAppTypes` — list user app types *(probed 2.5.2.135)*
- `GET /hub2/appsList` → `systemAppTypes[]` lists the built-in app types (`id`, `name`, `description`, `category`, `menu` = `Apps` / `Automations` / `Integrations`, `deprecated`, `allowNewInstances`); the Add Built-In dialogs show the ones not `Hidden` or deprecated. `userAppTypes[]` has the same shape for user code, and `apps[]` is the installed-app tree *(probed 2.5.2.129)*.
  - Each `apps[]` node's `data` carries `id`, `appTypeId`, `name` (the label), `type` (the app type's name, whatever the label) and `disabled`; child apps sit in `children[]`. Read in an app with `httpGet` on loopback, the answer's `resp.data` is a `java.util.HashMap`, and so is `/installedapp/statusJson/{id}`'s *(probed 2.5.3.147, C-8 Pro, throwaway driver)*.
- `GET /hub2/devicesList` — list all devices *(probed 2.5.2.135)*. Each entry's `data` carries `dni`, `type` (the driver name) and `currentStates` as a list of `{key, value}` *(probed 2.5.2.139, C-7)*.
- `GET /hub/mdnsDevices` (firmware 2.5.0.126+) — services the hub has discovered via mDNS/Bonjour on the LAN (pre-commissioning visibility — HomeKit accessories, ESPHome devices, printers, AirPlay receivers, integration bridges). Response shape not yet HAR-verified; capture before parsing *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-5-0-available/163415/3))*.
  - The page loads its data from `GET /hub/mdnsDevices/json`: `{totalServiceTypes, totalEndpoints, serviceTypes: [{serviceType, count, endpoints: [...]}]}`; each endpoint has `name`, `server`, `ip4Address`, `port`, `macAddress`, `lastUpdated` (local time string), `rawJson`, plus `model`, `features` and similar where the TXT record carries them *(probed 2.5.2.139)*.
    - No endpoint has an IPv6 field. Under `_matter._tcp.local.` it lists only operational records reachable over IPv4 (Wi-Fi Matter devices, other hubs); the hub's own paired Matter-over-Thread nodes are absent, online or not, so this list cannot show whether a Thread node is advertising.
  - mDNS is **always on** — the hub is a permanent mDNS/Bonjour responder (HomeKit and Hub Mesh depend on it); there is no disable *(unmarked)*. The only toggle is **`restartBonjourOnSchedule`** (bool) on `GET /hub2/networkConfiguration` (firmware 2.3.9.184) — "periodically restart Bonjour," recommended OFF (periodic restarts trigger a LAN multicast storm). Neither `/hub2/hubData` nor `/hub/details/json` carries the flag *(probed 2.5.1.129)*.
  - `GET /hub/details/json` carries **`mdnsName`** — the advertised `.local` name (e.g. `hub-<name>`). Only mDNS field there; not an enable/disable flag *(probed 2.5.2.135)*.
  - A request to `http://<mdnsName>.local/<path>` answers `302` with `location: http://<hub IP>:80/<path>`, app API paths (`/apps/api/<id>/...`) included, so a browser that opens the hub by its mDNS name ends up on the IP origin *(probed 2.5.3.118–2.5.3.124; staff: [gopher.ny](https://community.hubitat.com/t/why-does-https-hubitat-local-redirect-to-https-hub-ip-address/157188/20))*.
    - A name in another domain (`hubitat.<your domain>`) is not affected *(community: [post 17](https://community.hubitat.com/t/why-does-https-hubitat-local-redirect-to-https-hub-ip-address/157188/17))*.
    - `GET /hub/advanced/localHostnameRedirectEnabled` returns `true` or `false`; `GET /hub/advanced/disableLocalHostnameRedirect` and `/hub/advanced/enableLocalHostnameRedirect` switch it at once, and the mDNS name then answers the request itself (`401` for an app API path without a token) *(probed 2.5.3.124; staff: [gopher.ny](https://community.hubitat.com/t/why-does-https-hubitat-local-redirect-to-https-hub-ip-address/157188/22))*.
    - With the redirect off, a page opened at the mDNS name is a different origin from the IP-based `fullLocalApiServerUrl`, so its calls to that URL fail in the browser (see the CORS entry below) *(probed 2.5.3.124, Hub Inspector 6.3.2 dashboard)*.
- **Wi-Fi: no channel or signal is exposed** *(absent 2.5.2.134, C-8 Pro on Ethernet: admin bundles, Groovy API reference, native MCP, thebearmay's endpoint list, the forum's endpoint wiki and search, guessed paths)*.
  - `GET /hub2/networkConfiguration` gives `hasWiFi`, `wifiDriversInstalled`, `wifiMessage`, `wlanAddr` and `wifiNetwork` (both `null` when not on Wi-Fi). `hasWiFi` is `false` on a C-8 Pro that has the radio but uses Ethernet, so it is not a capability flag, although thebearmay's Hub Information driver reads it as one *(probed 2.5.2.134, C-8 Pro and C-7)*.
    - `GET /hub2/availableWiFiNetworks?reload=true|false` runs the Wi-Fi setup scan (~2.5 s) and returns a **plain list of SSID strings**: no channel, band, RSSI or BSSID. `GET /hub/advanced/getWiFiNetworkInfoAsyncStatus` only reports the progress of a join.
    - `/hub/advanced/setWiFiNetworkInfo[Async]?ssid=&psk=`, `deleteWiFiNetworkInfo` and `disconnectWiFi` change the connection. Guessed read-only paths (`/hub/advanced/getWiFiNetworkInfo`, `wifiStatus`, `/hub2/wifiInfo`) are 404.
- **IP settings: no endpoint exposes the DHCP lease's netmask** *(absent 2.5.2.134, C-8 Pro on DHCP: `networkConfiguration`, `ipSettings`, the admin network drawer)*.
  - In `GET /hub2/networkConfiguration`, `staticGateway`/`staticSubnetMask`/`staticNameServers` are the saved static-IP form values, not the live config: on a DHCP hub `staticGateway` can name a different host than the real gateway. `dnsServers` (= `dhcpNameServers` under DHCP) is live *(staff: [gopher.ny](https://community.hubitat.com/t/84194/15))*.
    - `GET /hub/advanced/ipSettings` returns the applied static settings on a static hub
  - but only `{"status":"dhcp"}` under DHCP. `GET /hub/networkTest/ping/gateway` pings the **live** gateway (plain-text ping output, first line `PING <gateway-ip> …`, ~2 s), the only source found for it; it follows the real default route, not an `x.x.x.1` guess or the `static*` fields *(probed 2.5.2.134, C-8 Pro on DHCP)*.
- `GET /hub/zigbee/getChildAndRouteInfoJson` — the coordinator's own Zigbee tables *(probed firmware not recorded)*.
  - Response `{status, devices, children, neighbors, routes}`: `neighbors` is the coordinator's neighbor table (`{id, lqi, age, inCost, outCost}`), `routes` its routing table (`{id, nextHopId, used, status, age, routeRecordState, concentratorType}`), `children` its directly-parented end devices.
  - This is the **coordinator's view only** — asymmetric; to learn how another router sees the coordinator you must still ZDO-probe that router.
  - The response also carries `topologyRefreshing` (boolean) and `topologyLastUpdated` (epoch ms). The first read of a session returned empty `neighbors` and `routes` with `topologyRefreshing: true` and `topologyLastUpdated: 0`, and a read 4 s later had 16 neighbours and 16 routes *(probed 2.5.2.139, C-7)*.
    - Later reads showed `topologyRefreshing: true` next to full tables, so the flag alone does not mean the tables are empty. On a mesh of about 112 devices the rebuild took more than 15 s, and in one run the tables were still empty after 15 s; a read about 2 minutes later returned 16 neighbours.
    - An unused `routes[]` slot is `{used: false, status: "Unused"}`.
- `GET /hub/zigbeeDetails/json` returns top-level `channel`, `panId`, `extendedPanId`, `powerLevel`, `networkState` and more, and `devices[]` entries `{id, name, type (driver name), lastMessage, ping, messageCount, shortZigbeeId, zigbeeId, lastActivity, active}` *(probed 2.5.2.139, C-7)*.
  - The top-level keys are `channel`, `panId`, `extendedPanId`, `weakChannel`, `enabled`, `networkState`, `inJoinMode`, `firmwareUpdateInProgress`, `firmwareUpdateAvailable`, `channels`, `healthy`, `devices`, `showPowerSelection`, `powerLevel`, `powerLevels`, `showReboot`, `showRebuild`, `showRebuildNetworkOnReboot`, `rebuildNetworkOnReboot`, `showInactiveDevicePing` and `inactiveDevicePingEnabled` *(probed 2.5.2.139, C-7)*.
    - None holds the hub's own IEEE; an app reads it from `location.hub.zigbeeEui` (see platform notes).
  - `devices[]` also lists the hub itself: `{name: "This hub", shortZigbeeId: "0000", messageCount, active}`, with no `id`, `type` or `zigbeeId`. Code that treats every entry as a device must skip short address `0000` *(probed 2.5.3.148–2.5.3.149, C-7 and C-8 Pro; false 2.5.3.140, C-7)*.
    - Its `messageCount` counts ZCL frames the hub sends, not all radio traffic. Each `he raw` command a driver sent added 1, whether unicast to an online device, to an offline one, to an address no device holds, or broadcast to `0xFFFC` *(probed 2.5.3.149, C-8 Pro, throwaway driver, `/zigbeeLogsocket` captures)*.
    - A frame the hub answers adds 1 for the answer. An attribute report, a read response and a write response with the disable-default-response bit clear did; one with the bit set, and a Groups "get membership" response with it clear, did not. A plug `refresh` (5 reads, 4 of whose responses were answered) added 9 *(probed 2.5.3.149, C-8 Pro, throwaway driver, `/zigbeeLogsocket` captures)*.
    - An OTA Query Next Image request adds 1, for the hub's response *(probed 2.5.3.148, C-7, count polled every 2 s against a `/zigbeeLogsocket` capture)*.
    - It rises when the hub transmits, not when the frame it answers arrives: answers to sleepy end devices counted 2–7 s after the frame, every time *(probed 2.5.3.148, C-7, count polled every 2 s)*.
    - A ZDO request sent with `he raw` (a Zigbee Workbench Mgmt_Lqi_req) adds 1 *(probed 2.5.3.149, C-8 Pro)*. The ZDO requests the hub makes on its own do not count: three IEEE_addr responses (`0x8001`) arrived with no rise *(probed 2.5.3.148, C-7, count polled every 2 s)*.
    - It does not count the coordinator's network-layer frames: over 10 minutes it rose only with the answered frames *(probed 2.5.3.149, C-8 Pro)*.
    - Over 20 minutes on a 30-device mesh, outside one device's rejoin, it rose 43 while 388 frames came in, 43 of which call for an answer *(probed 2.5.3.148, C-7, count polled every 2 s against a `/zigbeeLogsocket` capture)*.
    - The hub receives its own `0xFFFC` broadcast: `/zigbeeLogsocket` shows it as a frame from `0000`, with the hub's own ZCL sequence number in place of the one in the `he raw` string *(probed 2.5.3.149, C-8 Pro)*.
  - `lastMessage` has the form `yyyy-MM-dd'T'HH:mm:ssZ` with a `+0000` offset (no colon), and is null for some devices whose `lastActivity` is set (4 of 54 on one hub). A device entry has no power-source field, and `ping` was true for all 54 devices, mains and battery alike *(probed 2.5.2.139, C-7)*.
- `GET /hub2/chart/data?deviceId={id}&attribute={name}` (firmware 2.5.0.135+) — historical attribute trace from a **separate** store than the main events DB; retention 31 days OR 1000 values, whichever caps first. Independent of events-DB churn — useful when the events store has been compacted but a long-window trace is still wanted. Response shape not yet HAR-verified *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-5-0-available/163415/4))*.
- `GET /hub/zigbee/healthStatus` and `GET /hub/zwave/healthStatus` (firmware 2.4.1.154+) — dedicated per-radio health probes *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-1-available/152087/5))*. **Response is a plain text body of `true` or `false`**. Content-Type is `text/html;charset=utf-8` — misleading, the body is the literal text `true`/`false`, NOT JSON *(probed 2.5.0.143)*. Use for cheap up/down badges; use `/hub/zigbeeDetails/json` / `/hub/zwaveDetails/json` when per-device mesh info is needed.

- **Small read endpoints** *(probed 2.5.2.135, C-8 Pro)*, with the format each answers:
  - `GET /modes/json` → `{modes: [{id, name, icon, conditions: []}], currentModeId, selectedModeManager: "builtIn", modeManagerAppId, legacyModeManagerAppId, easyModeManagerAppId}` *(probed 2.5.2.135, C-8 Pro)*.
  - `GET /hub/messages` → `{messages: [String], mode: {locationId, id, icon, name}, hsm: null, hsmAlert: null}` *(probed 2.5.2.135, C-8 Pro)*.
  - `GET /hub/cloud/checkForUpdate` → `{"status":"NO_UPDATE_AVAILABLE"}` on the newest build, otherwise `{version, upgrade, releaseNotesUrl, hubCount, accountEmails: [String], status, beta}` *(probed 2.5.2.135, C-8 Pro)*.
  - `GET /hub/cpuInfo` → `text/plain`, `Processors 4` and `Load Average 0.27` on two lines, a trailing newline, the load unrounded (`0.6399999999999999`). *(probed 2.5.2.135, C-8 Pro, a blank hub and a hub in daily use)*
  - `GET /hub/advanced/*` answers plain text, not JSON: `stateCompressionStatus` `disabled`, `databaseSize` `2` (MB, rounded *(staff: [gopher.ny](https://community.hubitat.com/t/84590/2))*
    - ), `internalTempCelsius` `35.0`, `event/limit` `Maximum event count: [11]`, `maxEventAgeDays` `31`, `maxDeviceStateAgeDays` `7`, `ntpServer` `No value set`, `getExcessiveLoadThreshold` `33`, `zipgatewayVersion` `7.18.3`, `getLimitedAccessAddresses` `<html><body>no limit set</body></html>`, `getDNSFallback` `true`, and `freeOSMemoryLast` and `freeOSMemoryHistory` as CSV (`Date/time,Free OS,5m CPU avg,Total Java,Free Java,Direct Java`, then `MM-dd HH:mm:ss,<KB>,<load>,<KB>,<KB>,<KB>` rows, one row for `Last`) *(probed 2.5.2.135, C-8 Pro, a blank hub and a hub in daily use)*.
      - `GET /hub/allowSubnets` answers `Not set` or a comma-separated list of subnets.
  - `getExcessiveLoadThreshold` is the "App N generates excessive hub load" limit, in percent of uptime since boot, and answered `33` on C-7 and C-8 Pro hubs *(probed 2.5.2.129–2.5.3.103, five hubs)*. What the limit does to app code is in the platform notes, under the pending-events bullet.
  - `GET /hub2/networkConfiguration` also carries `lanAutoneg`, `hubVersion`, `wifiDriversInstalled`, `hasEthernet`, `hasWiFi` and `restartBonjourOnSchedule`; `GET /hub2/hubMeshJson` has `hubList`, `modeHubId`, `sharedDevices`, `hubMeshToken`, `fullRefreshInterval`, `hubMeshEnabled`, `privateDevices`, `availableLinkedDevices`, `localLinkedDevices`, `migrationSourceHubs`, `migrationDestinationHubs` and four hub-variable lists. *(probed 2.5.2.135, C-8 Pro, a blank hub and a hub in daily use)*
  - `GET /hub2/cloudBackups` → `{backups: [{type: "cloud", hubUID, hubVersion, platformVersion, createTime, createTimeSort, createTimeOrig, fileSize, path, thisHub, canDelete, ...}], message, zigbeeDisabled, zwaveDisabled, zwaveJsEnabled, fullLocalBackupSupported, hasCloudBackupEntitlements, ...}` *(probed 2.5.2.135, C-8 Pro, a blank hub and a hub in daily use)*;
    - `GET /hub2/userBundles` and `/hub2/userLibraries` → `[]` with none installed, else lists of `{id, name, namespace, ...}`; `GET /hub/matterDetails/json` → `{enabledByPreference, installed, enabled, installFailed, installInProgress, rebootRequired, threadReadyForPairing, networkState, ipAddresses: [{interface, address}], fabricId, devices: []}`.
  - `GET /hubMesh/localLinkedDevice/{id}` → a JSON object (`deviceId`, `hubName`, `deviceDisplayName`, `deviceType`, `deviceAttributeStates`, `deviceCommands`, ...) for a device, `{}` for an unknown id *(probed 2.5.2.135, C-8 Pro)*.

## Hub settings and network test endpoints (write or act)


These `GET` requests change a hub setting or start work on the hub:

- `GET /hub/advanced/limitAccess?subnets=<CIDR,…>` or `?addresses=<IP,…>` sets the UI access limit and answers `done, access limited effective immediately`; `=none` clears it. *(docs: [2.3.9 release notes](https://community.hubitat.com/t/release-2-3-9-available/138312/18))*
  - A list containing `100.64.0.0/10` was refused with `invalid subnets, use CIDR notation (like 192.168.4.3/24)`; `/24` and `/28` lists were accepted *(probed 2.5.3.107, C-8 Pro)*.
    - Once set, `getLimitedAccessAddresses` returns the entries separated by `<br/>` (`<html><body>192.0.2.0/28<br/>198.51.100.0/28</body></html>`), so code that strips tags must turn `<br/>` into a separator first. `GET /hub/allowSubnets` still answered `Not set` with a subnet limit in force: it does not report this setting.
    - The hub keeps one list: each `subnets=` or `addresses=` call replaces it whole, in either order, and `getLimitedAccessAddresses` then shows only the last call's entries. So an `addresses` list sent after a `subnets` list cuts off every client the subnet list allowed that is not in the new list.
- **Two separate source-IP filters.** `/hub/allowSubnets` (2.2.9) refuses clients outside private address space unless their subnet is listed: the hub "will accept incoming connections from private address IPs and subnets explicitly defined" there, and a 10.x client needs no configuration *(staff: [gopher.ny](https://community.hubitat.com/t/80715/2), [gopher.ny](https://community.hubitat.com/t/80702/2))*.
  - It is set with `/hub/allowSubnets?<subnet>,<subnet>` (CIDR accepted since 2.2.9.129), cleared with `?none`, and read without a parameter. Refused connections are logged.
  - `limitAccess` (2.3.9) is an allowlist of addresses, and of subnets since 2.3.9.174; "Pressing and holding Network reset button restores access" *(staff: [gopher.ny](https://community.hubitat.com/t/138312/13), [gopher.ny](https://community.hubitat.com/t/138312/18))*.
  - The 2.3.9.160 notes say a change takes effect at the next reboot; on 2.5.3.107 it applied at once, and the list was still enforced after a Safe Mode reboot requested from the Diagnostic Tool, and an `X-Forwarded-For` header naming a listed address did not get a blocked client in (`Empty reply from server`) *(probed 2.5.3.107, C-8 Pro)*.
  - Holding the network reset button restored access, and afterwards `getLimitedAccessAddresses` answered `no limit set` *(probed 2.5.3.107, C-8 Pro)*.
- **Which ports the limit covers.** A change applies at once to the main UI on 8080 only. The Diagnostic Tool on 8081 picks it up at the next reboot: with a list set and no reboot, an unlisted client still got `200` from 8081; after a reboot it was refused *(probed 2.5.3.111, C-8 Pro)*.
  - Clearing the list opens 8080 at once, but 8081 stays closed to unlisted clients until the next reboot.
  - After a reboot, an unlisted client sees: 8081 refusing the TCP connection; 80, 443, 8080 and 8443 accepting it and closing with no reply; 39501 still answering (a `POST` got `200`), so LAN messages to drivers keep arriving *(probed 2.5.3.111, C-8 Pro)*.
    - A full TCP port sweep from that client before and after differed only by 8081; the other open high ports changed number across the reboot.
  - With a list that named none of the Apple Home devices, HomeKit integration commands from the Home app still reached the hub's devices, both before and after a reboot *(probed 2.5.2.139, C-7)*.
    - Not tested: UDP, and Hub Mesh (8083) from a hub missing from the list.
- **The 2.5.3 Network Settings page** is one UI chunk, `vue-hub2-network-settings.min.js`, in place of `networking-drawer`, `network-test` and `mdns-devices` *(source: `vue-hub2-network-settings.min.js`, 2.5.3.108–2.5.3.124)*.
  - It reads the access limit from `GET /hub/advanced/getLimitedAccessAddressesJson`, which returns `supported` (bool), `enabled` (bool), `mode` (`unrestricted` with no limit, `addresses` or `subnets`), `entries` (a list) and `clientAddress`, the address the hub sees for the caller, which is the one to keep in a list *(probed 2.5.3.108–2.5.3.124, C-8 Pro)*.
  - It saves with `POST /hub/advanced/limitAccessJson`, form fields `mode` (`unrestricted`, `subnets` or `addresses`) and `entries` (newline-separated); a refusal carries `code: CURRENT_CLIENT_EXCLUDED` and `clientAddress` when the new list would shut out the caller *(source: `vue-hub2-network-settings.min.js`, 2.5.3.108–2.5.3.124)*.
  - Whether the hub enforces that guard or only the page does is untested. DNS saves with `POST /hub/advanced/dnsSettings`, form fields `dhcpNameservers`, `staticNameservers` and `useDNSFallover` *(source: `vue-hub2-network-settings.min.js`, 2.5.3.108–2.5.3.124)*.
  - The page lists mDNS services from `/hub/mdnsDevices/json` *(source: `vue-hub2-network-settings.min.js`, 2.5.3.124)*;
  - on 2.5.3.108 no UI chunk called it *(source: UI chunks, 2.5.3.108)*.
  - `/hub/networkTest/ping/gateway` answers as before *(probed 2.5.3.108–2.5.3.124, C-8 Pro)*.
- `GET /hub/advanced/setExcessiveLoadThreshold/{n}` stores a new threshold and answers `done, reboot the hub to apply`; the getter keeps answering the old value until the reboot, and the new value survives later reboots. Outside 20 to 100 it answers `Excessive load threshold must be between 20 and 100` *(probed 2.5.2.139, C-8 Pro)*.
- `GET /hub/advanced/maxEventAgeDays/{days}` stores a new event age limit and answers `done`; the getter returns the new value at once, with no reboot *(probed 2.5.3.111, C-8 Pro)*. `GET /hub/advanced/maxDeviceStateAgeDays/{days}` answers `done` the same way *(probed 2.5.3.111, C-8 Pro, rewriting the current value only)*.
- `/hub/eventsJson` and `/logs/eventsJson` apply the hub's maximum event count (`event/limit`) per event name, as device histories do: each held at most 11 rows of one name with the count at 11, except one `/hub/eventsJson` name with 13 *(probed 2.5.3.136–2.5.3.144, C-8 Pro and C-7)*.
- With `maxEventAgeDays` at 31, `/hub/eventsJson` and `/logs/eventsJson` held no row older than 31 days, including names below the `event/limit` count *(probed 2.5.3.111, C-8 Pro)*. `maxEventAgeDays` sets that age for both lists: raised to 40, both still held their oldest rows (`HUB` and `LOCATION` `manualReboot`) at 34 days *(probed 2.5.3.117, C-8 Pro)*.
- `GET /hub/networkTest/speedtest` runs `wget` on one fixed 10,485,760-byte file from Amazon S3 in `us-east-2` to `/dev/null` and answers with wget's plain-text output, HTML-escaped (`&apos;`), about 885 characters; the last line holds the rate, as `(10.7 MB/s)`. It is one stream, download only, with no latency figure *(probed 2.5.3.111, C-8 Pro, no hub security, throwaway driver)*.
  - A C-8 Pro on 100BASE-T read 10.6 to 10.7 MB/s, with one run of 3.31 MB/s in the same minute, so one sample proves little. `/hub/networkTest/ping/<host>` sends 3 pings and takes about 2 s; it accepts `gateway` or an address. An app or driver can call both over loopback (`http://127.0.0.1:8080`) with `asynchttpGet`.

## Hub details and location settings


- `GET /hub/details/json` is the Hub Details page's data: `hubName`, `platformVersion`, `hardwareVersion`, `hubUID`, `macAddress`, `ipAddress`, `zipCode`, `latitude` and `longitude` (numbers), `currentTime`, `sunrise` and `sunset` (`2026-10-14T11:09:00+0000`, on the minute), `timeZone`, `timeZones`, `timeFormat`, `dateFormat`, `tempScale`, `ttsCurrent`, `ttsVoices`, `mdnsName`, `hubRegistered`, `users` *(probed 2.5.2.135)*.
- `POST /location/update` with JSON `{name, timeZone, latitude, longitude, clock, dateFormat, zipCode, temperatureScale, voice, mdnsName}` saves them and answers `{"success": true, "message": null}`; a new latitude and longitude apply to apps at once, without a reboot. The page offers a reboot when the time zone changed *(probed 2.5.2.135; source: vue-hub2-hub-details-drawer.min.js, 2.5.2.135)*.
- **Set the hub clock with `POST /location/updateTimeJson`, JSON `{"time":"2026-12-05T23:01:05.252Z"}` (an ISO 8601 UTC instant, what `new Date().toJSON()` gives).** It answers `{"success":true,"message":null}` *(probed 2.5.0.159–2.5.3.146, C-8 Pro; source: vue-hub2-hub-details-drawer.min.js, 2.5.0.159–2.5.3.146)*.
  - A failure is HTTP 200 too, so check the body: a bad `time` or none answers `{"success":false,"message":null}` *(probed 2.5.0.159–2.5.3.146, C-7 and C-8 Pro)*.
  - `POST /location/updateTime` takes the hub's local time as the whole body, with no parameter name: `05 Dec 2026 18:09:21`, `Content-Type: application/x-www-form-urlencoded`. It answers `{"status":"time changed successfully","currentTime":"2026-12-05 18:09:21 EST"}` *(probed 2.5.0.159–2.5.3.146, C-8 Pro)*.
  - An unpadded day works too; an unpadded hour was not tried *(probed 2.5.3.146, C-8 Pro)*.
  - It answers `{"status":"time changed failed",…}` with HTTP 200 for a form `time=garbage` *(probed 2.5.0.159–2.5.3.146, C-7 and C-8 Pro)*,
  - and also for a well-formed time sent as `time=…` and for an ISO instant sent as JSON *(probed 2.5.0.159–2.5.3.146, C-8 Pro)*,
  - or as form *(probed 2.5.3.146, C-8 Pro)*.
  - A `GET` on either path is a 404 *(probed 2.5.0.159–2.5.3.146, C-7 and C-8 Pro)*.

## Hub variables admin API


From 2.5.2.133 the Hub Variables page is a native page at `/hub/variables`, and `/installedapp/direct/hubVariables` redirects there *(false 2.5.2.129; probed 2.5.2.133)*. Earlier firmware serves it as a built-in app at `/installedapp/direct/hubVariables` → `/installedapp/configure/{id}` *(probed 2.5.2.129)*. The new page uses a JSON API:

- `GET /hub2/variables` → `{timeZone, variables[]}`; each variable has `name`, `type` (`integer`, `bigdecimal`, `boolean`, `string`, `datetime`), `value` (always a string), `linked`, `meshEnabled`, `sourceName`, `connectorId`, `connectorType`, `connectorOptions[]`, `usedBy[]`, `connectorUsedBy[]` *(probed 2.5.2.133)*.
  - A local variable also has `sourceName` `Local`, `sourceIp` and `connectorLabel` null; `usedBy` rows are `{id, label}` of the apps that called `addInUseGlobalVar`; `connectorOptions` is `Variable`, `Illuminance`, `Humidity`, `Dimmer`, `Volume`, `ColorTemp` for an integer, `Variable`, `Temperature` for a bigdecimal, `Variable`, `Presence`, `Acceleration`, `Contact`, `Motion`, `Water`, `Switch`, `Lock` for a boolean, `Variable` for a string and `DateTime` for a datetime *(probed 2.5.2.135)*.
- Refusals and their messages *(probed 2.5.2.135)*:
  - a name that exists, 400 "The name already exists or the value is invalid."; an unknown type, 400 "Select a supported variable type."; a value that does not fit, 400 "The value does not match the variable type.";
  - an empty name, 400 "Use a name of 1-255 characters without leading/trailing spaces, control characters, or quotes, backslashes, ~, [, ], :, <, >." (a space or `!` inside a name is accepted); a variable that does not exist (update, rename, remove), 400 "This variable no longer exists. Refresh the table.";
  - an `update` whose `expectedValue` is not the current value, or that has none, 409 "The value changed while you were editing. Reopen the editor and try again."; removing a variable in use, 400 "This variable or connector is in use. Refresh and review the affected apps before deleting it.".
- A DateTime `create` with `mode` `unset`, `date` or `time` stores `9999-99-99T99:99:99.999-9999`, `2027-01-02T99:99:99.999-9999` or `9999-99-99T15:07:00.000-0400` (created in October, in America/Toronto); `datetime` stores the date and time in the location's zone *(probed 2.5.2.135)*.
- **`POST` JSON to `/hub2/variables/{create,update,rename,remove,createConnector,removeConnector}`; success is `204`, failure is `400`/`409` with `{"message": …}`.** `create` takes `{name, type, value}`, plus `mode` (`datetime`, `date`, `time`, `unset`), `date` (`yyyy-MM-dd`) and `time` (`HH:mm:ss`) for a DateTime *(probed 2.5.2.133)*.
  - `update` takes the same fields plus `expectedValue`, the value last read: a mismatch returns `409`. `rename` takes `{name, newName}`; `remove` and `removeConnector` take `{name}`; `createConnector` takes `{name, connectorType}` from `connectorOptions`. All of them check the value against the type.
- `remove` and `removeConnector` refuse a variable or connector in use (`usedBy`/`connectorUsedBy`). The built-in Easy Mobile Dashboards pick up new connector devices on their own, so a new connector is in use at once; delete the connector device (`/device/forceDelete/{id}/json`) before removing the variable *(probed 2.5.2.133)*.

## Hub CSV endpoints


- The `freeOSMemoryHistory.csv` / `freeOSMemoryLast.csv` CPU column changed from load average to CPU % in firmware 2.4.4.129, so values on either side of that firmware are not comparable *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*.
- The `freeOSMemory*` CSV column **order** has drifted across firmwares (multiple times), which silently breaks positional parsers (`split(',')[index]`) with no exception: wrong values, not a crash. Parse by header-name→index: build a name→index map from the header row and look up each field by name; warn or bail if an expected header is absent. This likely applies to other `/hub/advanced/*` CSV endpoints too *(unmarked)*.
- `freeOSMemoryHistory` has one row every 5 minutes, and its `Free OS`, `Total Java`, `Free Java` and `Direct Java` values are in KB: a 20 MiB array held by a throwaway app raised `Total Java − Free Java` by 20.4–20.9 MiB *(probed 2.5.3.108, C-8 Pro, throwaway app holding known allocations)*.
- `Total Java − Free Java` counts garbage not yet collected, so it swings within each hour (about 15 MiB on a quiet C-8 Pro, more than 100 MiB on a busy one). The lowest value of each hour tracks what apps still hold: on the quiet hub, holding 5 and 2 MiB raised it by 5.1–5.3 and 1.5–2.1 MiB, against ±0.6 MiB between empty hours. No endpoint reports one app's share *(probed 2.5.3.108, C-8 Pro, throwaway app holding known allocations)*.
- `Free OS` does not follow the Java heap: when `Total Java` grew by 16.6 MiB, the hourly peaks of `Free OS` stayed within 1 MiB of their earlier level. A falling `Free OS` curve is therefore no evidence of a growing heap, or the reverse *(probed 2.5.3.108, C-8 Pro, throwaway app holding known allocations)*.

## Hub database backups


- `GET /hub2/localBackups` lists the stored local backups as `{name, createTime, createTimeOrig}` *(probed 2.5.2.129)*.
- `GET /hub/backupDB?fileName=latest` makes a new backup, **stores it as a local backup** (`<date>~<version>~manual.lzf`) and returns it as a download (`Content-Disposition: attachment`). On a C-8 Pro it took 34 s for 6.7 MB, and the list stayed at 13 entries afterwards. The hub UI's "create and download" and the device page's "backup now" both use it; no endpoint makes a backup without storing it *(probed 2.5.2.129)*.
- **Full local backup (2.5.3).** `GET /hub2/createFullLocalBackup` makes one and returns it as a download; the Backup and Restore page lists it as the "Full local backup" download URL *(source: vue-hub2-backup-restore.min.js, 2.5.3.149)*. On a C-7 it took about 95 s and kept running on the hub after the client gave up; `/hub/backup/statusJson` read `fullLocalBackupInProgress: true` until it was stored. `GET /hub2/downloadLocalBackup?fileName=<name>` downloads a stored one *(probed 2.5.3.149, C-7)*.
  - `/hub2/cloudBackups` reports `fullLocalBackupSupported` and `fullLocalZWaveBackupSupported`; the latter was true on a C-7 running Z-Wave JS, and a full backup made while it ran Z/IP listed `hasZWave: false` *(probed 2.5.3.149, C-7)*.
  - The file is a `.tar.gz` of `manifest` (key=value lines: hub uid, hardware and platform version, Zigbee channel, PAN ids, network keys and frame counters, Z-Wave version and network key, File Manager totals), `dbBackup.lzf`, `fileManager.tar.gz` and, on Z-Wave JS, `zwaveJsBackup.tar.gz` (`zw.backup.format=zwave-js-v1`). It holds the radio network keys, so it is a secret *(probed 2.5.3.149, C-7)*.
  - File Manager content is capped at 100 MiB per backup: the manifest reads `file.manager.limit.bytes=104857600`, and the page warns that files over it are excluded *(probed 2.5.3.149, C-7; source: vue-hub2-backup-restore.min.js, 2.5.3.149)*.
- **Cloud migration screen (2.5.3).** It offers the hub database (always), "File Manager files" ("Copies files from the backup into File Manager") with a sub-option "Delete existing files first", Zigbee radio settings and Z-Wave radio settings; without the sub-option, files already on the target hub are kept *(probed 2.5.3.149, C-8 Pro, migration screen from a C-7 backup)*.
- `GET /hub/backupDB?fileName=<name>` downloads a stored backup. `/hub/backup/statusJson` reports `{backupInProgress, restoreInProgress, cloudBackupInProgress, fullLocalBackupInProgress, cloudRestoreInProgress}` *(probed 2.5.2.135)*.
- **Restore previews (2.5.3.148).** The redesigned full restore screen "shows what the backup contains, what can be restored, and the result for each part" *(staff: [gopher.ny, 2.5.3.148 release notes](https://community.hubitat.com/t/167413/4))*. The Backup and Restore and Migrate pages check a backup before restoring it *(source: vue-hub2-backup-restore.min.js and vue-hub2-migrate.min.js, 2.5.3.148)*:
  - `GET /hub2/inspectSavedFullLocalBackup?fileName=<name>` checks a saved full local backup before the restore dialog opens; the page needs `success` and `backup.localBackupName` equal to the name *(source: vue-hub2-backup-restore.min.js, 2.5.3.148)*. For a backup that is not a full one it answers `{"success": false, "message": "The selected full local backup is no longer available."}`, and it answers 404 on 2.5.3.147 *(probed 2.5.3.148, C-8 Pro; probed 2.5.3.147, C-8 Pro)*. Not tried on a full backup.
  - `POST /hub2/prepareCloudRestore?fileName=<path>` stages a cloud backup and returns `{success, restoreToken, zWaveDetails, message}`; `POST /hub2/discardPreparedCloudRestore?restoreToken=<token>` releases it when the user changes the selection or leaves *(source: vue-hub2-backup-restore.min.js, 2.5.3.148)*. Not called.
- **One incident of a corrupt database.** On a hub whose database had stopped recording, `POST /hub/reboot` with JSON `{"rebuildDatabase":true,"purgeLogs":false}` led to the `/brokenDatabase` page ("Corrupt database found") *(probed 2.5.3.114, C-8 Pro, one incident)*.
  - Recovery: `GET /hub/softResetNow?mac=<MAC, upper case, no colons>` (the call that page makes; local backups survive it), then on the fresh hub `GET /hub2/restoreLocalBackup?fileName=<name>`, which needs no login, answers `{"success":true}` and reboots. The restore took about 84 s, and hub security returned with it.
  - Everything saved after that backup was gone.

## Hub UI over HTTPS


- `/hub/advanced/certificate` is the page that takes a custom certificate and private key for the hub UI's HTTPS *(community: [tessus](https://community.hubitat.com/t/166827/1))*.
- **An EC certificate can leave HTTPS dead.** On a C-7 running 2.5.2.139, a certificate with an EC (prime256v1) key saved without error, and after a reboot the HTTPS port answered nothing, with no certificate error; an RSA certificate then worked *(community: [tessus](https://community.hubitat.com/t/166827/1), posts 1, 3, 6 and 8)*.
  - Staff call it a bug: 2.5.3 is to reject an unusable certificate with an error and name the supported types on the page *(staff: [gopher.ny](https://community.hubitat.com/t/166827/4))*.
  - Staff expect EC keys to work, since the JVM supports them, and are trying to reproduce the failure *(staff: [gopher.ny](https://community.hubitat.com/t/166827/7))*.
  - Until that is settled, an RSA certificate is the safe choice *(inferred: from the report above)*.
- **Recovering from SSL-only mode.** The SSL-only flag is stored in the hub database; Hubitat support can clear it remotely on a cloud-connected hub, and `GET /hub/advanced/disablessl` turns it off locally *(staff: [gopher.ny](https://community.hubitat.com/t/166827/4))*.

## Process monitor / auto-reboot controls


- `GET /hub/advanced/disableHubProcessMonitor` / `GET /hub/advanced/enableHubProcessMonitor` — toggle the hub's process watchdog. **Widened in firmware 2.4.3.137**: these now ALSO control the critical-CPU auto-reboot added in 2.4.3.133 (the platform auto-reboots if CPU stays at a critical level for ≥15 min; suppressed during the first hour of uptime) *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-3-available/157204/6), [2.4.3.137](https://community.hubitat.com/t/release-2-4-3-available/157204/7))*.

## Platform versions and the Diagnostic Tool (port 8081)


- **The Diagnostic Tool is a separate process at `http://{hub_ip}:8081` (plain HTTP only, not relayed by `cloud.hubitat.com`).** It keeps running when the main platform is down *(probed 2.5.1.183 and 2.5.2.124; docs: [Hubitat Diagnostic Tool](https://docs2.hubitat.com/en/user-interface/advanced-features/hubitat-diagnostic-tool))*.
  - Its UI asks for the hub's MAC address and stores the returned token in the browser's `localStorage` under `hubitat-diagnostic-tool-token`; the MAC is in `GET /hub/details/json` → `macAddress`, which needs an admin session when hub security is on. The two reads below answer **without** that login, on hubs with and without hub security.
  - Both return `application/json`. CORS allows only `https://findmyhub.hubitat.com`, so a browser page served from the hub can't read them; call them server-side (an app's `httpPost` to `http://127.0.0.1:8081` works, sync and async).

- `POST :8081/api/versions`: platform versions stored on the hub and restorable from the tool, `{"success":true, "hubList":["hub-2.5.2.120", …], "currentVersionExecuting":"hub-2.5.2.124"}`. Strip the `hub-` prefix. `GET` returns 404 *(probed 2.5.1.183 and 2.5.2.124)*.
- `POST :8081/api/hubInfo`: `{hubId, uv, hasServices, hubAvailable, pv, ip, hubTime, hv, stableVersion}`. `pv` is the running platform (`hub-` prefixed), `hv` the hardware model, `uv` the tool's own version, `stableVersion` the fallback release the tool's "switch to stable" installs. `hubId` carries a trailing `\n` *(probed 2.5.1.183 and 2.5.2.124)*.

The tool's page (`/js/vue-updateTool.min.js`) makes these calls for its buttons *(source: vue-updateTool.min.js, tool 1.1.136, 2.5.3.103)*:

- `POST /newLogin`, body the MAC upper case without colons, `Content-Type: application/x-www-form-urlencoded`: `{"inProgress":false, "success":true, "message":"<token>"}` and a `UTSESSION` cookie. A wrong MAC answers HTTP 200 with `"success":false`. The page sends the token as `Authorization: Basic <token>` only to `GET /checkLogin`, which answers 200 with any token or none *(probed 2.5.3.103, C-8 Pro)*.
- Download Latest Version: `POST /api/updateTime` with the UTC time as text (`2026-10-17 21:5:9`, unpadded), then `POST /api/getLatest`, which answers `{"getLatest":"success"}` without a login. Progress is in `GET /setupStatus`, `{inProgress, success, message}`. When the latest public release is already stored it reports `"success":false` with the message `Latest version 2.5.2.139 is already installed`, the only place the tool names that version. It fetches the latest public release on a beta-enrolled hub too *(probed 2.5.3.103, C-8 Pro)*.
- Restore Previous Version: `POST /api/versions`, then `GET /api/switchVersion/hub-<version>`, which answers `{success, …}` and reboots the hub. The page then polls `GET /hubStartStatus`, `{inProgress, success, message}` *(source: vue-updateTool.min.js, tool 1.1.136, 2.5.3.103)*.
- `GET /api/switchToStable` installs `stableVersion` from `/api/hubInfo`, an older fallback build, not the latest release: 2.5.1.182 on a hub running 2.5.3.103 *(probed 2.5.3.103, C-8 Pro; source: vue-updateTool.min.js, tool 1.1.136)*.
- `POST /hub/shutdown` (no body) is the Settings page's "Shut down": it answers `{"message":"Hub shutting down"}` and the hub stops answering within 30 s *(probed 2.5.3.149, C-8 Pro; source: vue-hub2-settings chunk, 2.5.3.149)*.
- Other calls on the page: `/api/rebootHub`, `/api/shutdownHub`, `/api/safeMode`, `/api/softResetHub`, `/api/factoryResetHub`, `/api/resetZigbee`, `/api/resetZwave`, `/api/backups`, `/api/downloadBackup/`, `/api/downloadLatestBackup`, `/api/latestBackupFileInProgress`, `/api/currentTime` *(source: vue-updateTool.min.js, tool 1.1.136, 2.5.3.103)*.

Downloading a release so it becomes restorable is a main-platform endpoint:

- **`GET /hub/advanced/downloadPlatform/{line}`: downloads the latest stable release of a version line and adds it to the `/api/versions` list.** `{line}` is the line's digits without dots: `250` for 2.5.0.x, `234` for 2.3.4.x. The request blocks until the download completes (about 97 s on a C-8 Pro), then answers plain text `success` *(probed firmware not recorded, C-8 Pro)*.
  - `251` answered `failed` after about 10 s on two C-8 Pro hubs, three times on one, while `244` on the same hub downloaded 2.4.4.156 and raised its stored list to six builds. A stored-build limit is therefore not the cause, and 2.5.1 could not be made restorable this way *(probed 2.5.3.147, C-8 Pro)*.
  - An unknown line answers `incorrect version` immediately. Both are HTTP 200 with `text/html`, so check the body. The download drops free OS memory sharply (about 900 MB to 370 MB on a C-8 Pro). It is a GET that changes hub storage: call it from a button, never from a link that prefetching could follow.

A firmware update without the UI uses the calls the Check for Updates page makes, all `GET`:

- `/hub/cloud/checkForUpdate` answers `{status: "UPDATE_AVAILABLE" | "NO_UPDATE_AVAILABLE", version, upgrade, beta, …}` *(probed firmware not recorded, C-8 Pro, before an update to 2.5.3.105)*.
- `/hub/cloud/updatePlatform?allHubs=false&purgeLogs=false&version=<v>` answers `{"success":"true"}` and starts the download and the reboot. `/hub/cloud/checkUpdateStatus` then reports `DOWNLOAD_IN_PROGRESS` with a `percent`, then `UPDATE_STARTED`; the hub was back on the new build in about 5 to 10 minutes *(probed firmware not recorded, C-8 Pro, two updates to 2.5.3.105)*.
- `allHubs=true` updates every hub on the account, release hubs included, so send `allHubs=false` *(inferred from the update page's script `vue-hub2-software-update.min.js`, never run with `allHubs=true`)*.

## Code push details


- `GET /driver/ajax/code?id={ID}` — get driver source + version: keys `id`, `source`, `status`, `version` *(probed 2.5.2.135)*
- `POST /driver/ajax/update` — push driver code (id, version, source form-encoded) *(unmarked)*
- Same pattern for apps: `/app/ajax/code`, `/app/ajax/update` *(probed 2.5.2.135)*
- POST body: `id={ID}&version={VERSION}&source={URL_ENCODED_SOURCE}` *(probed 2.5.2.135)*
- Use `--data-urlencode "source@{FILEPATH}"` to auto-encode file contents *(spec: curl manual, `--data-urlencode`)*
- Response: `{"id":..., "version":..., "status":"success"}` on success *(probed 2.5.2.135)*
- `GET /driver/ajax/code?id={ID}` returns the current source whatever `version` it is given: on a driver at version 11, `version=1`, `version=10` and `version=999999` each returned version 11, the identical source and status `success`. `version` is a save counter, so this endpoint cannot return an earlier source *(probed 2.5.3.123, C-8 Pro)*.
- **`POST /app/ajax/update` recompiles and re-reads `definition()`: on firmware 2.5.2.128 a push changed `category`, `description`, `menu`, `singleInstance` and `importUrl` with no Save in the editor.** Read them back from `GET /app/list/single/data/{id}` *(probed 2.5.2.128, throwaway app types)*.
  - `oauth: true` in `definition()` does not enable OAuth on push or install; that takes the editor's OAuth button (`oauthClientId` stays null, `/hub2/userAppTypes` `oauth` stays empty). For apps, `singleThreaded` was not found on any endpoint on 2.5.2.128, so whether a push applies it is untested.
  - For devices, `/device/fullJson/{id}` exposes `device.deviceTypeSingleThreaded` and a driver push applies it at once (below) *(probed 2.5.2.139, C-7)*.
  - A driver push likewise picks up new commands, capabilities and preference inputs on a device-page reload *(unmarked)*.
- A driver push whose `definition()` drops `singleThreaded: true` applies to the existing device at once: `/device/fullJson/{id}` showed `device.deviceTypeSingleThreaded` false right after the push, with no re-save *(probed 2.5.2.139, C-7)*.
- **`lastModified` moves on every successful code save, and only then.** *(probed 2.5.3.103, throwaway app, driver and library types)*
  - In `/hub2/userAppTypes`, `/hub2/userDeviceTypes` and `/hub2/userLibraries` (`lastModified` and `updateTime`), it changed on `POST /{app|driver}/ajax/update` and on `POST /{app|driver|library}/saveOrUpdateJson` with an `id`, including a save of an identical source; it did not change on a save rejected for a compile error.
  - A library save leaves its consumers' `lastModified` unchanged. The value is printed to the second (`2026-10-18T22:05:53+0000`), so two saves landing in the same second would carry the same value: code that keys a cached fact to `lastModified` should re-read an item whose fact was read within a second or two of it.
  - Re-importing a bundle from its zip URL (`GET /bundle2/uploadZipFromUrl`) updates its members in place, keeping their ids, and moves `lastModified` on every member, including one whose source is unchanged *(probed 2.5.3.103, throwaway bundle of a library, a driver and an app)*.
  - The importer can fetch a zip from the hub's own File Manager at `http://127.0.0.1:8080/local/<name>`; the same file by the hub's LAN address answered `Cannot retrieve zip file` *(probed 2.5.3.103)*.
  - The code editor's Save button posts JSON to `/{app|driver|library}/saveOrUpdateJson` *(source 2.5.3.103, `/ui2/js/vue-hub2-{app|driver|library}-code-editor.min.js`)*.
- **`GET /hub2/userLibraries` is slow and carries no source.** Each entry has a `source` key that is `null`; the whole response for 26 libraries was 18 KB yet took 11–20 s, against under 1 s for the app and driver lists on the same hub *(probed 2.5.3.103)*.
- **An app type's OAuth can be turned on but not off.** `GET /app/updateOAuth?id=<type>&oauthEnabled=true` (what the code editor's OAuth dialog sends) and a `POST /app/edit/update` with `oauthEnabled=true` turn it on *(probed 2.5.2.139, throwaway app type)*.
  - `GET /app/updateOAuth` with `oauthEnabled=false` answers `{"success":true}` and leaves it on, a `POST /app/edit/update` without `oauthEnabled` leaves it on, and the editor offers no way to turn it off. `/hub2/userAppTypes` `oauth` is empty until it is turned on.
  - An app that wants its endpoints closed revokes its token instead: once the filter's cache of a used token runs out, every request is refused.
- **A single-item list endpoint carries what the lists omit.** `GET /app/list/single/data/{id}` and `GET /driver/list/single/data/{id}` return a one-element list: `importUrl`, `source`, `private`, `installedAppCount` or `installedDriverCount`, `oauthClientId` and more. `GET /library/list/single/data/{id}` has `usedByAppTypeCount` and `usedByDeviceTypeCount`. `GET /library/ajax/code?id=` returns a library's source, whose `library(...)` header holds its `importUrl:` *(probed 2.5.1.147)*.
- **Bundles.** `GET /bundle/list/json` lists each bundle with `appTypeIds[]`, `deviceTypeIds[]`, `libraryIds[]`, `sourceUrl` and `private`; `/hub2/userBundles` gives only a prose `content` string for the members. `GET /bundle2/uploadZipFromUrl?url=&pwd=&private=` imports a bundle and `GET /bundle/deleteJson/{id}?full=true` deletes one *(probed 2.5.1.147)*. A bundle zip holds an `install.txt` and an `update.txt`, listing the namespace, the bundle name and `kind file` lines *(probed 2.5.3.103)*.
- **Library save and delete.** `POST /library/saveOrUpdateJson` takes `{id, source, version}`, the same contract as apps and drivers, and `GET /library/edit/deleteJson/{id}` deletes a library. A library save leaves the lock version of the apps and drivers that include it unchanged *(probed 2.5.1.147)*.
- **`#include` in the two source reads.** `GET /{app|driver}/ajax/code` returns the source with its `#include` lines intact; `GET /{app|driver}/downloadFull/{id}` returns the flattened source, with `// library marker` lines. The flattening happens at read time, so `downloadFull` of a consumer shows a library's new text right after the library save. Whether the running consumer picks up the change without a re-save of the consumer was not tested *(probed 2.5.1.147)*.
- **A failed write changes nothing.** A compile error answers `{"status":"error","errorMessage":…}` from `/{app|driver}/ajax/update` and `{"success":false,"message":…}` from `saveOrUpdateJson`, and the previous source and lock version stay. A stale lock version answers `Version does not match…` *(probed 2.5.1.147)*.
  - The stale-version error names the current one: `Version does not match, attempting to update version 1, current version is 2`. A missing or empty `version` counts as 0 and is refused the same way, as is one above the current *(probed 2.5.3.148, C-8 Pro, throwaway app)*.
  - The hub compiles the posted source before it checks the version: a broken source with a stale version answers the compile error. A small valid source with `version` 0 is refused in about 0.15 s, and its error gives the current version without reading the stored source *(probed 2.5.3.148, C-8 Pro, throwaway app)*.
  - `GET /app/ajax/code` and `GET /app/list/single/data/{id}` both return the full source along with the version. A successful `/app/ajax/update` answers `{id, version, name, status}`, without the source *(probed 2.5.3.148, C-8 Pro, throwaway app)*.

## Create new app/driver types


- `POST /app/saveOrUpdateJson` — create new app (or `/driver/saveOrUpdateJson` for drivers) *(probed 2.5.2.135)*
- Content-Type: `application/json` *(probed 2.5.2.135)*
- Body: `{"source": "...", "version": 1}` *(probed 2.5.2.135)*
- Response: `{"success":true, "message":"", "id":..., "version":1}` *(probed 2.5.2.135)*
- No auth cookie needed *(probed 2.5.2.135)*

## Cross-hub publish


- `GET /hub/publishCode/{type}/{id}` — start publishing to other hubs (`{type}` is `driver` or `app`) *(unmarked)*
- `GET /hub/publishCode/status` — poll distribution status *(unmarked)*
- Response: `{"success":true,"completed":bool,"hubs":[{"id":"...","name":"...","status":"Pending|Done"}]}` *(unmarked)*

## File Manager files over HTTP


- `GET /hub/fileManager/json` → `{path, freeSpace, backupSelection, files[]}`; each file is `{id, name, size, date, type, backupIncluded}` *(probed 2.5.2.135)*. An app reads it with a synchronous `httpGet` to `http://127.0.0.1:8080`, `resp.data` parsed as a Map *(probed 2.5.3.144, C-8 Pro, no hub security)*. The File Manager page itself is `/hub/fileManager`; `/hub2/fileManager` and `/ui2/fileManager` are 404 *(probed 2.5.3.144, C-8 Pro)*.
- `GET /local/{fileName}` serves a File Manager file. The content type follows the extension: `.txt` is `text/plain` and opens in the browser, `.log` is `application/octet-stream` and downloads *(probed 2.5.2.129)*. `.json` is `application/json`, and a missing file is a 404 HTML page (`text/html;charset=utf-8`) *(probed 2.5.2.135)*.
- `GET /local/{fileName}` needs no login on a hub with hub security: with no session, every top-level file tried (`.html`, `.js`, `.css`, `.json`, `.csv`, `.txt`, `.log`, `.md`, `.jpg`, binaries) came back 200 with its content, while `/hub/fileManager/json` on the same hub redirected to `/login` *(probed 2.5.2.139, two hubs with hub security)*.
  - Anyone on the LAN who knows a file's name can read it, so a File Manager file must not hold anything the hub's login is meant to protect. `/local/` itself is a 404, so it doesn't list the files, and `..` in the path is a 404 too. Files inside folders were not tried.
- `POST /hub/fileManager/delete` does not remove a folder, even an empty one: `{name, type}` with `type` `dir`, `folder` or `directory`, or with no `type`, each answered `{status: false}` and the folder stayed; the files inside it deleted with `{name, type: "file", folder}` *(probed 2.5.3.149, C-8 Pro)*.
- A soft reset leaves File Manager as it was: after one, every file and folder, subfolder contents included, was still listed with the same sizes, while the devices and apps were gone and the hub name was back to the default *(probed 2.5.3.149, C-8 Pro)*.
- In the list, `path` is null at the top folder, `freeSpace` a number of bytes, `backupSelection` `{excludedFiles: 0}` on a hub that excludes nothing, and every file's `size` and `date` (epoch milliseconds) are strings *(probed 2.5.2.135)*.
- `POST /hub/fileManager/upload` (`/hub/fileManager/upload/{folder}` for a folder) takes multipart form data with the file in the field `uploadFile` and answers `{"success": true, "status": "Successfully uploaded {name}"}` *(probed 2.5.2.135; source: vue-hub2-file-manager.min.js, 2.5.2.135)*.
- A raw multipart upload whose file part lacks `;filename=…;type=…` (`-F "uploadFile=@path"` alone) answers `{"success": true}` and does not replace the file's content, only its modified date. Send the field name, the filename and the content type together (`-F "uploadFile=@path;filename=name.html;type=text/html"`) *(probed firmware not recorded)*.
- The Z-Wave device firmware updater (Settings → Z-Wave Details) offers the files in the File Manager folder `firmware`: `GET /hub/zwave/deviceFirmware/files` → `{success, files: [name]}` lists that folder only, and its upload button posts to `/hub/fileManager/upload/firmware`. Files in the top folder or in `firmware-binaries` are not offered *(probed 2.5.3.149, C-7, Z/IP)*.
  - `GET /hub/zwave/deviceFirmware/devices` → `{success, devices: [{nodeId, label, batteryPowered}], available}`; `GET /hub/zwave/deviceFirmware/details?nodeId=<n>` → `{success, nodeId, targets: [{target, firmwareId, firmwareIdHex, version, label}]}`; `GET /hub/zwave/deviceFirmware/progress?nodeId=<n>` → `{success, progress: {percent, stage, status}}`, `stage` `IDLE` when nothing runs *(probed 2.5.3.149, C-7, Z/IP)*.
  - Two different Zooz models reported the same firmware id, `0x0510`, in `targets`, so the id does not tell their files apart *(probed 2.5.3.149, C-7, Z/IP)*.
  - **Online firmware discovery (Z-Wave JS):** `GET /hub/zwave/deviceFirmware/available?nodeId=<n>` → `{success, updates: [{updateId, version, normalizedVersion, channel, changelog, downgrade, region, targets}]}` *(probed 2.5.3.149, C-7, Z-Wave JS)*.
    - The update fields other than `updateId` and `targets` match the Z-Wave JS firmware update service's response (v3 adds `region`), so the list most likely comes from that service *(inferred: field names, [zwave-js/firmware-updates](https://github.com/zwave-js/firmware-updates/))*.
    - Older versions are listed with `downgrade: true`, and the list is not filtered by hardware revision: a Zooz ZEN51 on 1.90 was offered 1.70 and 1.80, though 1.80 is for the newer hardware only *(probed 2.5.3.149, C-7, Z-Wave JS)*.
    - `POST /hub/zwave/deviceFirmware/startAvailable` with `{nodeId, updateId}` → `{success, progress}`; `progress` reports `STARTING` "Downloading and verifying firmware", then `SENDING` "Transferring <i> of <n> fragments", then `DONE` or `FAILED` with the status text *(probed 2.5.3.149, C-7, Z-Wave JS)*.
    - `progress` keeps the last result after the transfer ends, e.g. `FAILED` "The transferred image does not match the Firmware Target" *(probed 2.5.3.149, C-7, Z-Wave JS)*.
  - **Batch updates:** `GET /hub/zwave/deviceFirmware/batchCandidates?nodeId=<n>` → `{success, fingerprint: {manufacturerId, productType, productId, hardwareVersion}, devices: [{nodeId, label}]}`, the nodes sharing that fingerprint; `GET /hub/zwave/deviceFirmware/batchProgress` → `{success, batch: {active, stage, status, items}}`, `stage` `IDLE` when none runs *(probed 2.5.3.149, C-7, Z-Wave JS)*.
- `POST /hub/fileManager/delete` takes JSON `{name, type: "file", folder}` and answers `{"status": true}`, or `{"status": false}` when there was no such file *(probed 2.5.2.135; source: vue-hub2-file-manager.min.js, 2.5.2.135)*.

## Device discovery


- `GET /device/listJson?capability={capability}` — list devices with a specific capability. Takes the full `capability.switch` form (a bare `switch` returns nothing). A comma-separated list, the form multi-capability inputs use, returns the devices that have any of them *(probed 2.5.2.129)*.
  - e.g. `capability=capability.battery`, `capability=capability.notification`
  - Returns `[{"id":N,"name":"...","label":"...","displayName":"..."},...]`
  - Useful for populating device picker inputs programmatically
- `GET /device/list/all/data` — every device as one flat JSON list, each row with the keys of a parent device's `fullJson` `childDevices` rows (`id`, `name`, `label`, `displayName`, `deviceNetworkId`, `deviceTypeId`, `deviceTypeName`, `type` `sys`/`usr`, `parentDeviceId`, `status`, `createTime`, `lastActivityTime`, ...) *(probed 2.5.2.135)*.
- Multiple drivers can share a name; `data.source` on `/hub2/devicesList` disambiguates — **`System`** (built-in Hubitat driver, usually what you want), **`Linked`** (Hub Mesh receiver-side proxy whose `on()`/`off()` are no-ops that emit no events), **`User`** (user-installed custom driver) *(probed 2.5.2.129)*.
  - Filter `source=='System'` for a built-in when the hub already has a device using it. `GET /device/drivers` → `{"drivers":[{"id","name",...}]}` lists every driver, built-in ones included (e.g. Virtual RGBW Light, Virtual Fan Controller), and `GET /driver/list/data` returns the same as a list.
  - (E.g. "Virtual Switch" often has both a System and a Linked variant sharing the name.)
- **Label fields differ across endpoints:** on `/hub2/appsList` the user label is in `data.name` (there is no `data.label` key); on `/hub2/devicesList` `data.name` is the display name (the label when there is one) and `data.secondaryName` the device name when a label hides it, else `""` (there is no `data.label`) *(probed 2.5.2.135)*; `installedapp/configure/json/{id}` exposes it as `app.label` *(probed 2.5.2.135)*.
- **Find a device by hardware model:** read `device.data.model` from `GET /device/fullJson/{id}` (e.g. a Zigbee model string) — do NOT filter by driver name, since a device can be paired to any generic driver whose name won't mention the model *(probed firmware not recorded)*. Pre-filter candidates via `/hub2/devicesList` `data.isZigbee` to bound the per-device `fullJson` calls (`/hub2/devicesList` itself does not carry `data.model`) *(probed 2.5.2.135)*.
- **`controllerType` sits under `device`:** `GET /device/fullJson/{id}` has no top-level `controllerType`; the field is `device.controllerType`. `ZGB` (Zigbee) and `LNK` (Hub Mesh linked) were read, and null for LAN and virtual devices, with no top-level key *(probed 2.5.2.124–2.5.3.123, C-8 Pro)*. `ZWV` (Z-Wave), `MAT` (Matter), `HKC` (HomeKit Controller), `BLE` (Bluetooth) and a null for cloud devices rest on the older test alone *(probed 2.5.2.124, C-8 Pro)*.
- **Classify a device by the hub's flags, not its driver name.** Every `/hub2/devicesList` node's `data` carries `isZigbee`, `isMatter`, `isZwave`, `isLinked` (Hub Mesh), `isNetwork` and `isVirtual`. A device on a Zigbee thermostat driver had `isZigbee` false and no radio behind it, so the driver name says nothing about the radio *(probed firmware not recorded, C-8 Pro; probed 2.5.3.123, C-8 Pro)*.
  - The combinations seen were none, `isNetwork`, `isVirtual`, `isLinked`, `isZigbee`, `isLinked` with `isVirtual`, `isMatter` with `isNetwork`, and `isMatter`.
  - A device with none of the flags is a driver that reaches its own LAN or cloud device (no parent), an integration child (`device.parentAppId` set in `fullJson`) or a component endpoint (`device.parentDeviceId` set) *(probed firmware not recorded, C-8 Pro)*.
  - A component sits under its parent's node in the list, so its protocol is the parent's *(inferred: the nesting in the child-devices bullet below)*.
  - `/device/fullJson/{id}` carries the same flags as `device.*` fields, one to one: `zigbee`, `ZWave`, `matter`, `bluetooth`, `virtual`, `network` and `linkedDevice` match `isZigbee`, `isZwave`, `isMatter`, `isBluetooth`, `isVirtual`, `isNetwork` and `isLinked` *(probed firmware not recorded)*.
- **Hub Mesh remote (consumed) device identity:** a consumed remote carries its source in **`remoteDeviceUrl`** (in both `/hub2/devicesList` `data.remoteDeviceUrl` and `/device/fullJson/{id}` `device.remoteDeviceUrl`), format `http://<sourceHubIP>:<port>/device/edit/<sourceDeviceId>` — parse for source hub IP + device id *(probed firmware not recorded, C-8 Pro)*.
  - The remote marker is `data.isLinked == true`; `remoteDeviceUrl == '#'` marks an **orphaned link** (source hub gone/unreachable). On `fullJson`, `device.meshEnabled` is false and `device.isLinked` is null on remotes — rely on `remoteDeviceUrl` (non-empty, non-`#`) instead.
- **Field semantics — `isOrphan`:** `isOrphan` (in `/hub2/devicesList`) / `device.orphan` (in `fullJson`) is a **mesh/radio orphan** state — a lost radio parent/route — NOT "no apps subscribe." For unreferenced devices ("no apps subscribe") use `appsUsing[]` / `appsUsingCount` from `GET /device/fullJson/{id}` *(unmarked)*.
- **Hub Mesh discovery and transport (what admits a peer):** discovery is plain mDNS: each hub advertises `_hubitat._tcp` on port 80 with TXT keys `hubMeshProtocol` (observed `1.0`), `hubUID` (a UUID), `id` (the hub MAC), `platformVersion`, `hubVersion` (model) and `hubMeshEnabled`. The data transport is **TCP 8083**, open only on mesh-enabled hubs *(probed 2.5.2.134, C-8 Pro; source: vue-hub2-hub-mesh, 2.5.2.134)*.
  - Linking is **not** automatic from discovery: a peer only connects after its 64-char Hub Mesh token is entered on the other hub. A LAN host that merely advertises a well-formed `_hubitat._tcp` record draws no connection and leaves no entry in the target's `/hub2/hubMeshJson` `hubList`. The 8083 wire format is undocumented.
  - The admin UI drives the link via `/device/{generate,set,show}HubMeshToken`, `/device/addToMesh/{id}`, `/device/createLinked/{hubId}/{deviceId}`, `/hub/advanced/{enable,disable}HubMesh`, `/device/hubMeshReconnect`, `/device/hubMeshFullRefreshNow`.
- **Child devices in the admin endpoints** *(probed 2.5.2.135, throwaway parent app and driver)*:
  - in `/hub2/devicesList`, a driver's children are nested under the parent device's node (`parent: true`, each child `child: true`), while an app's children are top-level nodes with `parent` and `child` both false.
  - `GET /device/fullJson/{id}` of a child has `device.parentAppId` or `device.parentDeviceId` (a number, the other null), `device.isComponent` (Boolean) and `device.displayAsChild` (null when not set), and an app's child also a top-level `parentApp` (the parent's app record); the parent app is not in `appsUsing`.
  - A parent device's `fullJson` has `hasChildren: true` and `childDevices: {"<parentId>": [rows]}`, each row with the device's identity fields (`id`, `name`, `label`, `deviceNetworkId`, `type` `usr`/`sys`, ...) and `isComponent` as the string `"true"`/`"false"`.
  - An app's `statusJson` has `childDeviceCount` and `childDevices: [{id, name}]` (`name` is the display name). `/device/forceDelete/{id}/json` deletes a child like any device (`{"status":"success"}`, its `uninstalled()` runs) and on a parent device also deletes its children.

- **Video streams** (`capability "RTSPStream"` devices, see [platform notes](hubitat-platform-devices.md#capabilities)): the hub serves the stream as MJPEG at `/hub2/videoStream/{deviceId}.mjpg` and checks the source with `POST /hub2/videoStream/{deviceId}/validate` (JSON reply with `success`, `message`, `width`, `height`) *(unmarked)*.

### Per-device event history

- `GET /device/eventsJson/{id}` — the device's recent event list as a JSON array (works on secured hubs via an authenticated session). Each row: `name`, `value`, `unit`, `descriptionText`, `source` (DEVICE/APP/…), `type`, `date` (ISO-8601 with tz offset), `producedBy`, `triggered`, `isStateChange`, `physical`, `digital`, `deviceId` *(probed 2.5.0.158, hub security on; probed 2.5.2.135)*.
  - **`physical` vs `digital`** is set by the driver; no Zigbee, Z-Wave or LAN protocol carries it. A driver marks the next report after one of its own commands `digital`, and any other change is `physical`, whatever caused it *(staff: [bcopeland](https://community.hubitat.com/t/165029/5); staff: [bravenel](https://community.hubitat.com/t/lutron-variables-physical-and-digital-interactions-in-2-3-5-104/114227/7))*.
    - So `physical` means "not commanded by this hub": a light switched from the Lutron app, or by a Lutron scene the hub triggered, arrives as `physical` *(staff: [bravenel](https://community.hubitat.com/t/lutron-caseta-physical-vs-digital/65992/10))*.
    - It is not guaranteed for every device or driver *(staff: [mike.maxwell](https://community.hubitat.com/t/96180/10))*.
    - Rule Machine's physical triggers fire only on `type` `physical`, so any other value (`manual`, say) never fires them *(staff: [bravenel](https://community.hubitat.com/t/25634/81))*.
    - The built-in Lutron driver and Generic Zigbee Outlet both emit `digital` for hub commands and the Lutron driver `physical` for the rest *(probed 2.5.3.133–2.5.3.136, eventsJson)*.
    - Matter devices set neither (both false → treat as unknown) *(probed 2.5.0.158)*.
  - **Row counts:** ~11–190 rows per device were seen on a busy hub *(probed 2.5.0.158)*.
    - The cap is `maxEvents` rows **per attribute name**, applied by pruning some minutes after the write, not when the event is stored: a virtual device with `maxEvents` 11 returned all 36 rows (20 on one attribute, 16 on another) at once and about 10 min later, a second one held 40 rows of one attribute right after writing and 11 about 14 min later, and the same device with 20 + 16 new rows on two attributes held 11 + 11 hours later *(probed 2.5.2.135, virtual devices)*.
    - The pruning runs every 5 minutes on the clock: a device that wrote 1,450 to 2,800 rows held them all until the next minute ending in 0 or 5, then fell to 11 per attribute within about 8 s (seen at 19:25, 19:35 and 19:50) *(probed 2.5.3.133, C-8 Pro, throwaway driver)*.
    - `GET /hub/cleanupDatabase` does the same pruning at once and answers `{"message": "DONE"}`: 1,465 rows were 65 when it returned 16 s later *(probed 2.5.3.133, C-8 Pro)*.
    - On 12 devices of a hub with security on, every attribute returned exactly 11 events, so a chatty attribute did not crowd out a quiet one *(probed firmware not recorded, 12 devices, 2026-09)*.
    - `unixTime` is present but null; parse `date` *(probed 2.5.0.158)*.
  - `/device/events/{id}` (no `Json`) is a Vue SPA shell — use `eventsJson`, not the HTML *(probed 2.5.0.158)*.

### Device state variables (driver `state`)

- `GET /device/fullJson/{id}` `device.homeKitCompatible` is true for a device whose user driver sets `homekitCompatible: true` in `definition()` *(probed 2.5.2.135–2.5.3.102, C-8 Pro, throwaway driver)*.
- `GET /device/fullJson/{id}` exposes a driver's Groovy `state.*` map as the **top-level `deviceState`** object — NOT under `device.state` (that key is empty/absent), and there is no `/device/state/{id}` endpoint *(regression 2.5.2.129–2.5.3.102, apps/tests/test-architecture-claims.sh; probed 2.5.2.135)*. Keys are entirely driver-author-defined (no platform contract), so use `deviceState` for per-device display/backup only — never for cross-device aggregation or assuming a key exists across drivers *(inferred: the keys come from driver code)*.

## Activity page (2.5.3)

The Activity page (`/activity/list`, Vue page `activity`) lists recent device events across the hub. It is new in 2.5.3: "Added an Activity page to search recent device events" *(staff: [gopher.ny, 2.5.3.148 release notes](https://community.hubitat.com/t/167413/4))*. `/activity/list` answers 404 on 2.5.3.136 *(probed 2.5.3.136)*.

- **Endpoints:** the page calls `GET /activity/events`, `GET /activity/devices` for its device picker and `GET /activity/apps` for its app picker. Its code is a numbered chunk whose number changes between builds *(source: vue-hub2-8734.min.js, 2.5.3.148)*.
  - Up to 2.5.3.147 the device picker read `/hub2/devicesList`, and `/activity/devices` answers 404 on 2.5.3.147 *(source: vue-hub2-8656.min.js, 2.5.3.144; probed 2.5.3.147, C-8 Pro)*.
  - `GET /activity/devices` returns a list of `{id, name, roomId, roomName, defaultIcon, switchType}`, one per device; the page sorts it by name *(probed 2.5.3.148, C-8 Pro; source: vue-hub2-8734.min.js, 2.5.3.148)*.
  - `GET /activity/apps` returns a list of `{id, label}`, `id` a string *(probed 2.5.3.148, C-8 Pro)*. Which apps it includes is untested.
- **`GET /activity/events`** returns `{events, more}`: up to 100 events, newest first, `more` true when older ones remain. The next page is `?before=<time of the last event>&id=<its id>` *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
  - Paging through a whole history gave 1,063 events over 31 days in 11 pages, in order, with no duplicates, about 0.5 s a page *(probed 2.5.3.144, C-8 Pro)*. 121 events of one device came back in two pages, in order, with no duplicates *(probed 2.5.3.148, C-8 Pro)*.
  - The reply also carried `zone`, the hub's time zone name (`Canada/Eastern`) *(probed 2.5.3.144, C-8 Pro; false 2.5.3.147–2.5.3.148, C-8 Pro)*.
- **Event keys:** `id` (string), `time` (epoch ms), `device` (the device id; `null` for a mode change), `name`, `value`, `unit`, `type`, `oldest`, `producer`, `requester`, `triggered` *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*. `type` is `physical`, `digital`, `manual`, `null`, or `LOCATION_MODE_CHANGE` for a mode change *(probed 2.5.3.144, C-8 Pro)*.
- **`producer`** is `{href, key, label, copyright}` or `null`. `key` is `APP-<id>` when an app's command made the event and `DEV-<id>` when the device did (a command sent with `/device/runmethod`); `href` is the app's or device's page *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*. Of 1,063 events on one hub, 682 had an app producer, 209 a device producer and 172 none *(probed 2.5.3.144, C-8 Pro)*.
  - The page words them "Produced by" and, for `DEV-<id>` of the event's own device, "Reported by device" *(source: vue-hub2-8656.min.js, 2.5.3.144; source: vue-hub2-8734.min.js, 2.5.3.148)*.
- **`triggered`** is a list of the same objects, shown as "Triggered": the apps subscribed to the event. An app subscribed to a switch appeared in `triggered` of that switch's events, those it caused and those it did not *(probed 2.5.3.148, C-8 Pro, throwaway app)*. Up to 7 apps per event were seen *(probed 2.5.3.144, C-8 Pro)*.
- **`requester`** is shown as "On requested by" / "Off requested by" *(source: vue-hub2-8656.min.js, 2.5.3.144; source: vue-hub2-8734.min.js, 2.5.3.148)*. It was `null` on every event seen, all from virtual devices or app commands *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*. The release notes say switch events show which app requested the change "when that information is available" *(staff: [gopher.ny](https://community.hubitat.com/t/167413/4))*.
- **`oldest`** is `true` on the earliest stored event of each device and attribute and never on mode events (113 of 113 pairs on one hub) *(probed 2.5.3.144, C-8 Pro)*. The earliest of 121 events of one device had it, and no other *(probed 2.5.3.148, C-8 Pro)*. The page says the hub keeps limited history for each attribute *(source: vue-hub2-8734.min.js, 2.5.3.148)*, so history ends where event retention does (`/hub/advanced/maxEventAgeDays`) *(inferred: from `oldest` and the page text)*.
- **`attributes=common`, the default, lists only some attributes:** `switch`, `contact`, `door`, `presence`, `smoke`, `water`, `carbonMonoxide`, `lock`, and mode changes *(probed 2.5.3.144–2.5.3.148, C-8 Pro, throwaway virtual devices)*.
  - Not listed, though each fired on a test device: `motion`, `acceleration`, `valve`, `windowShade`, `alarm`, `pushed`, `held`, `level`, `speed`, thermostat attributes, and measurements (`temperature`, `illuminance`, `power`, `energy`, `humidity`, `carbonDioxide`). HSM events are untested *(probed 2.5.3.144, C-8 Pro, throwaway virtual devices)*. The list is not each device's main attribute: a motion sensor whose `defaultCurrentState` is `motion` is left out.
  - **`attributes=all`** lists every attribute, `motion`, `level`, `temperature` and driver-specific ones included. The value is case-sensitive: `All`, `Common` or any other value answers 200 `{"message": "Invalid activity filter"}`, with no `events` *(probed 2.5.3.148, C-8 Pro)*.
- **Other filters** take a comma-separated list and combine with `attributes` *(source: vue-hub2-8734.min.js, 2.5.3.148)*:
  - `device=<id>[,<id>…]` restricts to those devices and lists every attribute of them (`motion`, `temperature`, `level`) *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
  - `room=<id>` keeps the default attribute list, restricted to the room's devices *(probed 2.5.3.144, C-8 Pro)*. The Unassigned room (`999999`) returns no events *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
  - `app=<id>` restricts to events the app produced or was triggered by; a non-numeric value answers `Invalid activity filter` *(probed 2.5.3.148, C-8 Pro, throwaway app)*. With an app selected, the page asks for all attributes *(source: vue-hub2-8734.min.js, 2.5.3.148)*.
  - `name`, `attribute`, `capability`, `q`, `search`, `type`, `limit` and `max` are ignored: each returns the same first page as no parameter *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
- **Search and the attribute picker run in the browser** over the events already loaded. Search covers device name, the action text, attribute, value, and the "Produced by" and "Triggered" labels *(source: vue-hub2-8656.min.js, 2.5.3.144)*.
  - While nothing matches and `more` is true, the page fetches the next page, so a search for a left-out attribute pages through the whole history and shows nothing. With an attribute chosen in the picker it does not fetch more *(source: vue-hub2-8734.min.js, 2.5.3.148)*.
  - The Filters panel holds Devices, Rooms and Apps, "Show attributes" (Common or All) and an Attribute picker listing the names among the loaded events *(source: vue-hub2-8734.min.js, 2.5.3.148)*.
- An app's `httpGet` to `http://127.0.0.1:8080/activity/events` gets the same JSON (200, `application/json`) on a hub without hub security *(probed 2.5.3.144–2.5.3.148, C-8 Pro, throwaway app)*. Not tried with hub security on.

## Device creation (virtual devices)


- `POST /device/save` with form-encoded fields: `name`, `label`, `deviceNetworkId`, `deviceTypeId` *(probed 2.5.2.135)*
- Returns HTTP 302 on success (redirect to the new device's edit page) *(probed 2.5.2.135)*
- The Add Device page creates a virtual device with `GET /device/createVirtual?deviceTypeId={driver id}`, which answers `{"success":true,"deviceId":N}`. Other query fields (`name`, `label`, `deviceNetworkId`) are ignored: the device is named after its driver, has no label, and gets a random UUID (version 4) as DNI. POST answers 405. An unknown, non-numeric or missing `deviceTypeId` answers 200 `{"success":true,"deviceId":0}` and creates nothing, so a client must check `deviceId` *(probed 2.5.3.133, C-8 Pro, throwaway devices)*.
- `createVirtual` runs the driver's `installed()` before it replies: the starting events are stored when the reply arrives (3 of 3 runs). They and the `installed()` log lines carry the driver's name (`Virtual Switch was turned off`, log name `Virtual Switch`), whatever the device is called next. Naming it afterwards with `POST /device/update` (below) runs nothing in the driver, and later events carry the new label *(probed 2.5.3.133, C-8 Pro, throwaway devices)*.
- `POST /device/update` with a `deviceNetworkId` another device holds answers 200 `{"status":"failure"}` and changes nothing in the record, the name and label included *(probed 2.5.3.133, C-8 Pro, throwaway devices)*.
- Delete a virtual device: `GET /device/forceDelete/{id}/json` → `{"status":"success"}` *(probed 2.5.2.135)*
- Change a device's driver (or name, label, room): `POST /device/update`, form-encoded, the device page's Save *(probed 2.5.2.129)*.
  - It replaces the whole record, so send every field: `id`, `version` (from `/device/fullJson/{id}` `device.version`), `name`, `label`, `deviceNetworkId`, `deviceTypeId`, `zigbeeId`, `maxEvents`, `maxStates`, `spammyThreshold`, `roomId`, `groupId`, `locationId`, `hubId`, `meshEnabled`, `retryEnabled`, `homeKitEnabled`, `dashboardIds`, `tags`, `defaultIcon`, `notes`, `controllerType`, `deviceTypeReadableType`, and `meshFullSync=on` when Hub Mesh full sync is on.
  - `meshFullSync` is a checkbox: leaving it out turns full sync off. The page sends unset fields as `""`, which the hub stores as `0` for `roomId`/`groupId`. `notes` keeps line breaks. A stale `version` is not rejected, so the last save wins, including a device page left open with older values.
  - A save built from this field list changed only the edited field.
  - `apps/tests/test-architecture-claims.sh` uses it to switch drivers *(regression 2.5.2.129–2.5.3.102, apps/tests/test-architecture-claims.sh)*.
  - It is also the only way to write a device's notes: an app gets `getNotes()` but `setNotes()` is not supported and `notes` is read-only on the device *(probed 2.5.2.129)*.
- **Changing a device's driver empties its `state`.** A `/device/update` that moved a device from one user driver to another of the same name in another namespace left `deviceState` empty, so a driver that keeps pairing keys there must pair again; the preferences, room and dashboard selections were kept. Fields the save sent as empty came back as `''`, or `0` for `roomId`/`groupId`, where `fullJson` had shown null *(probed 2.5.2.135, C-8 Pro, Android TV Remote device)*.
- `POST /device/update` answers `200` with `{"status":"success"}` (JSON) and does not redirect *(probed 2.5.2.135, C-8 Pro, throwaway driver)*.
  - The `zigbeeId`, `endpointId` and `controllerType` fields it carries are stored: with `controllerType=ZGB`, `/device/fullJson` shows `zigbee: true`, `zigbeeId`, `endpointId`, and `data` gains an `endpointId` entry; the driver then reads `device.zigbeeId` and `device.endpointId`, and the `zigbee` helpers print that endpoint instead of `null` *(probed 2.5.2.135, C-8 Pro, throwaway driver)*.
    - `device.getDataValue("endpointId")` stays null, because that `data` entry is a view of the field, and a code push to the device's driver clears the `endpointId` field again.
    - This is how a virtual device can be made to look like a Zigbee device for a driver that builds Zigbee command strings; nothing reaches a radio unless the driver sends them.
- The device page saves preferences with `POST /device/preference/save`, a JSON body `{"deviceId": <id>, "defaultCurrentState": "", "commandRetry": <bool>, "showOnHome": <bool>, "preferences": [{"name", "type", "value"}, …]}` listing every preference (bools as JSON booleans); `deviceId` with a partial or map-shaped `preferences` returns `success: true` and changes nothing *(probed 2.5.2.134, capture; probed 2.5.2.129, applied)*.
  - On 2.5.2.135 a partial list did apply: it changed the one preference it listed, kept the others, ran `updated()`, and answered `{"success":true,"message":null}`, as the full list does; a map-shaped list was not retried *(probed 2.5.2.135, throwaway Virtual Switch)*;
  - adding `settings[...]` fields to `POST /device/update` returns 500 *(probed 2.5.2.134, throwaway device)*.
- Delete a user driver type: `GET /driver/deleteDeviceType/{id}` (delete any devices using it first) *(probed 2.5.2.135, an unused user driver type)*

## Device swap and replace


**The Swap Device page (2.5.3)** replaces the Swap Apps Device app in the UI: "Redesigned Swap Devices as a step-by-step guide so you can review which apps will use the replacement before confirming" *(staff: [gopher.ny, 2.5.3.148 release notes](https://community.hubitat.com/t/167413/4))*. `/hub2/swapDevice/devices` is a 404 on 2.5.3.136, .140 and .142 *(probed 2.5.3.136, 2.5.3.140 and 2.5.3.142, three hubs)*.

- The page `swapDevice` calls three endpoints *(source: vue-hub2-swap-device.min.js, 2.5.3.144 and 2.5.3.148)*:
  - `GET /hub2/swapDevice/devices`: `[{id, name, room, features, displayCapabilities, dashboardTypes, currentStates: [{key, value}], defaultIcon}]` *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
  - `GET /hub2/swapDevice/{oldId}/{newId}`, the review: it changes nothing and returns `{original, replacement, token}`, each side `{id, name, features, apps: [{id, name}]}` *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
  - `POST /hub2/swapDevice/{oldId}/{newId}` with the header `X-Hubitat-Swap-Review: <token>` swaps, and answers 200 with the review's body *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
- **Error answers:** with no token or a wrong one the POST answers 400 `{"message":"Review the swap before confirming it."}`; the same token again after the swap gives 409 `{"message":"The devices or their apps changed. Review the swap again."}` *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
  - The review answers 409 `{"message":"These devices no longer share a supported function."}`, with no token, for a pair with no feature in common (Virtual Switch and Virtual Contact Sensor) *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*. The page offers as replacements only devices that share a feature with the original *(source: vue-hub2-swap-device.min.js, 2.5.3.144)*.
- **Which devices the list holds:** every device with no parent, disabled ones included; a user app's child device is left out *(probed 2.5.3.144–2.5.3.148, C-8 Pro, throwaway devices and app)*.
  - On one hub it listed 224 of 305 devices: the children of HomeKit Controller Integration and AirPlay Integration were in it, the other app children (78, Lutron's and user apps' among them) and all component children (3) were not. The old Swap Device app offered the same devices at the same moment *(probed 2.5.3.144, C-8 Pro, `parentAppId`/`parentDeviceId` from `/device/fullJson`)*.
- **What the swap does:** it exchanges the two device records, as the old app does (below): afterwards the old id holds the replacement's name, DNI, driver and attributes, and the replacement's id the old device *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*. The review does not refuse a replacement with fewer features: a Virtual Dimmer (`Switch`, `SwitchLevel`) was swapped for a Virtual Switch (`Switch`) *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*.
- The review's `apps` lists Easy Mobile Dashboard children that `/device/fullJson` `appsUsing` leaves out: 19 against 17 and 14 against 12 on two devices, the extra entries all dashboards *(probed 2.5.3.144, C-8 Pro)*.
- **From an app over loopback:** `httpGet` of the list and the review, then `httpPost` (empty body) with the token in `headers`, 200 in 32 to 52 ms; the 400 and 409 answers come back as an `HttpResponseException` with the JSON message in `response.data`, and a second review and POST swap the pair back *(probed 2.5.3.144–2.5.3.148, C-8 Pro, no hub security, throwaway app)*.
  - With hub security on, an app drives the same flow over loopback with the same answers *(probed 2.5.3.144, C-8 Pro, throwaway app)*.
  - In the execution that made the swap, the app's `DeviceWrapper` still gives the old network id and label; a `runIn` 3 s later reads the swapped ones *(probed 2.5.3.144–2.5.3.148, C-8 Pro, throwaway app)*.
- The old built-in app is still there, with no UI link to it: no UI chunk names `/installedapp/direct/swapDevice` *(source: all vue-hub2 chunks, 2.5.3.144 and 2.5.3.148)*. The URL still answers 302 to `/installedapp/create/{typeId}` (35 and 38 on two hubs) *(probed 2.5.3.144–2.5.3.148, C-8 Pro)*, whose instance shows `oldDev`, `newDev` and `closeApp` as before *(probed 2.5.3.144, C-8 Pro)*.
- `/device/replace?oldId=&newId=` is unchanged; the add-device page builds the query with `URLSearchParams` *(source: vue-hub2-add-device.min.js, 2.5.3.144 and 2.5.3.148)*.

**The Swap Apps Device app**, from before 2.5.3:

- **Swap Apps Device** (Settings) is a built-in app. `GET /installedapp/direct/swapDevice` → 302 `/installedapp/create/{typeId}` → 302 `/installedapp/configure/{id}`, a pending instance. Its `mainPage` has enum inputs `oldDev` and `newDev` (submitOnChange; options as `[{"<id>":"<label>"}]`) *(probed 2.5.2.129–2.5.2.135)*.
  - `newDev` gets its options only after `oldDev` is saved, and they are the devices the hub accepts as compatible. A `doSwap` button appears once both are set.
  - Clicking it (`POST /installedapp/btn`) only arms the swap: **the swap runs when the page next renders**, and every later render of that instance's page (a browser reload, a `GET /installedapp/configure/json/{id}`) swaps the two devices again, showing the same "has been replaced" message.
  - Delete the instance right after the one render that swaps, with `GET /installedapp/delete/{id}`, which does not render it. The page's Cancel button, relabelled Done after a swap, also deletes the instance (`/installedapp/forcedelete/{id}/quiet`) and sends the browser to the Apps list.
  - An app can open the instance itself: `httpGet` with `followRedirects: false` returns both 302s and their `Location`.
  - An instance left open is still there after 30 minutes. The page works in an `<iframe>` on an app page (no frame-blocking headers), and the admin chrome inside it can be removed with `#divSideMenu, #divMainUIMenu, #divMainUIHeader, #divMainUIFooter` *(probed 2.5.2.129)*.
- A settings save on an armed instance swaps again too: the response of `POST /installedapp/update/json` is a page render. Each open of `/installedapp/direct/swapDevice` creates a new pending instance, although the app type is single-instance, and a pending instance does not appear in `/hub2/appsList` *(probed 2.5.2.135)*.
- **What the click checks:** the swap refuses a child device in either input; the page then carries `error: "<id> is a child device"`, has no sections, and swaps nothing. It does not re-check capabilities: a `newDev` saved outside the offered list is swapped all the same. The same device in both inputs shows the "has been replaced" message and changes nothing, and a click with no `newDev` fails with a page error *(probed 2.5.2.135, throwaway devices)*. An app that drives the page has to check the offered list itself.
- **What the swap does:** it exchanges the two device records. Name, label, DNI, driver, capabilities, current states, room and `createTime` move between the two ids. Apps that used the new device before the swap now reach the old hardware. A second swap of the same two devices restores both records exactly *(probed 2.5.2.129–2.5.2.135)*.
  - App settings, subscriptions and app `state` are not touched, and `updated()` does not run, so every reference to the old id now reaches the new hardware. Event history stays with the id, so the old id's history continues with the new device's events. The old hardware ends up under the new device's id.
  - Verified with two virtual switches and with a Virtual Contact Sensor swapped for a Virtual Omni Sensor *(probed 2.5.2.129)*.
  - A check that the old id has lost its dependents therefore reports a successful swap as a failure. bravenel describes it as a DNI swap ("It swaps the DNIs of the two devices", [community thread 148552](https://community.hubitat.com/t/feedback-clarification-of-swap-versus-replace-device/148552/2)); the test shows more than the DNI moving *(staff: [bravenel](https://community.hubitat.com/t/feedback-clarification-of-swap-versus-replace-device/148552/2))*.
  - Hubitat excludes child devices because a child and its parent call each other's methods, and nothing maps those links ([thread 125101](https://community.hubitat.com/t/connector-support-in-swap-apps-device/125101), [110895](https://community.hubitat.com/t/feature-request-swap-devices-that-works-for-child-devices/110895)) *(staff: [bravenel](https://community.hubitat.com/t/connector-support-in-swap-apps-device/125101/3))*.
- The record that moves also carries the driver's data values, driver `state`, preferences, notes, tags, the disabled flag, the parent link of an allowlisted child (it stays a child of its integration, under its new id), a Hub Mesh linked device's link, and the Hub Mesh sharing setting: a shared device's entry in the hub's shared list moves to the other id with the record *(probed 2.5.2.135, throwaway drivers and devices, plus an AirPlay child, a Hub Mesh linked device and a shared Bluetooth child swapped and restored)*.
  - What the other hub's linked copy showed was not read.
  - What stays with the id: the swapped device's own child devices, so a parent swap leaves its children on the id, their calls to `parent` reach the driver that now has that id, and `getChildDevice()` on the moved parent finds none; and the driver's scheduled jobs, which fire on the id under whichever driver it now has (a pending `runIn` failed with `MissingMethodException` on a different driver).
  - No lifecycle method (`installed`, `updated`, `initialize`, `configure`) runs on either device, and the swap sends no events.
- **Eligibility:** `oldDev` listed only devices some app uses *(probed 2.5.2.129; false 2.5.2.135)*.
  - On 2.5.2.135 it lists every device that is not a child, including disabled devices and devices no app uses *(probed 2.5.2.135)*.
  - App-child devices are excluded except those of an allowlist of built-in integrations, added in 2.4.4.129: "whitelisted AirPlay, Wiz, HomeKit, Bluetooth and Tuya integrations to allow child device swaps" ([release notes](https://community.hubitat.com/t/release-2-4-4-available/161597)) *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*.
  - On one hub, children of AirPlay, Bluetooth and HomeKit Controller were listed; children of Lutron, Ecobee and every user app were not. Hub Mesh linked devices are listed *(probed 2.5.2.129–2.5.2.135)*.
  - Children of a device (component or not, built-in driver or user driver) and Hub Variable connector devices are not listed either *(probed 2.5.2.135)*.
  - The same release added a capability check on the target device *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*.
- `newDev` lists the other eligible devices that share at least one capability with `oldDev`, not counting Actuator, Sensor, Refresh, Configuration, Initialize, Polling and Battery. A superset is not required: a Virtual Switch and a Virtual Dimmer are offered for each other. HealthCheck, SignalStrength and PowerSource count. The same driver is not enough on its own: two devices whose only capability is Configuration are not offered for each other *(probed 2.5.2.135, throwaway drivers with one capability each)*.
- `GET /device/getReplacementOptions/{id}` → `[{"id":N,"name":"...","deviceTypes":[...]}]`, the candidates for the device page's Replace. `GET /device/replace?oldId=&newId=` returned `{"success":false,"message":"Failed to replace device"}` for two virtual switches the options call offered; it likely works only for radio devices. Its semantics are unverified *(probed 2.5.2.129–2.5.2.135)*. Its list follows a different rule from Swap Apps Device: candidates share an entry in `deviceTypes` (such as `Switch`, `Light`, `Graph`, `ContactSensor`), and child devices are included *(probed 2.5.2.135)*.
- `configure/json` returns an enum-multiple setting as a List (`["a","c"]`) and `statusJson` returns it as a JSON string. Echoing the List with Groovy `toString()` stores the string `"[a, c]"` *(probed 2.5.2.129)*.

## Run a device command (no Maker API)


- **`POST /device/runmethod` — invoke any command on a device via the admin-UI channel, without a Maker API token.** JSON body: `{"id": <deviceId>, "method": "<commandName>", "args": [{"type": "<paramType>", "value": <v>}, ...]}` (use `"args": []` for no-arg commands). Response: `{"success":true,"message":null}` *(probed 2.5.2.135, built-in virtual drivers)*.
  - Unlike a Maker API command or an app's `device.cmd()`, which each leave a `command-<name>` row (`type: "command"`, `descriptionText: "Command called: name(args)"`) in `/device/eventsJson`, a runmethod call leaves none.
  - Maker API hands a NUMBER parameter's argument to a built-in virtual driver as a BigDecimal with its scale (`"20.0"` arrives as 20.0) and a non-numeric one as the String.
  - To a driver written in Groovy it hands the text of an argument to a parameter declared `NUMBER` as an Integer when it is a whole number in Integer range (`50`, `-5`, `+5`, `007`, ` 5`), else as a Double (`20.0` arrives as 20.0 and `20.50` as 20.5, `1e2` as 100.0, `12345678901` as 1.2345678901E10, `NaN`, `5d`), and as the String when neither parses (`abc`, `0x10`, `1_000`); parameters declared `Number`, `number`, `DECIMAL`, `Decimal`, `STRING` or `ENUM` get the String *(probed 2.5.2.135, C-8 Pro, throwaway driver)*.
  - Arguments for a command declared without parameters answer 500 at once; any other count reaches the driver, which fails with a `MissingMethodException` in its log while the reply is 200, and a missing value calls a one-parameter command with null *(probed 2.5.2.135, C-8 Pro, throwaway driver)*.
- The POST runs the command before it answers: a driver command that paused 2 s answered in 2018 to 2035 ms (3 runs; Maker API the same, 2031 to 2094 ms) *(probed 2.5.2.135, C-8 Pro, throwaway driver)*.
  - The command's events are applied by the device's event queue afterwards, so a read right after the reply can still show the old state *(probed 2.5.2.135, see hubitat-platform-notes.md, "An event is not readable the moment it is sent")*.
  - An earlier note here said the POST returned before the command ran *(false 2.5.2.135)*.
  - Poll `GET /device/fullJson/{id}` (`device.currentStates` is a map keyed by attribute name, each entry with a `value`) until the expected state appears *(probed 2.5.2.135)*.
- `method` need not be a declared command: `{"method": "parse", "args": [{"type": "STRING", "value": "<description>"}]}` runs the driver's `parse(String)` with that description, answers `{"success":true,"message":null}`, and the events and state changes show in `/device/fullJson` and `/device/eventsJson` afterwards *(probed 2.5.2.135, C-8 Pro, throwaway driver)*. The value `parse` returns is ignored *(probed 2.5.2.135–2.5.3.102, C-8 Pro, throwaway driver)*. A no-argument driver method that is not a declared command ran the same way, with `"args": []` *(probed 2.5.3.124, C-8 Pro)*.
- **`/device/runmethod` does not enforce a parameter's `required` flag (`Mode*`) or an `ENUM` parameter's `constraints`: a command called with no argument received null, and an `ENUM` parameter received `"bogus"`.** Maker API and app callers were not tested *(probed 2.5.2.135–2.5.3.102, C-8 Pro, throwaway driver)*.
  - The device page's Run button doesn't check it either: with an `ENUM` parameter declared `required: true` (kept as `"required": true` in `/device/fullJson` `commands[].parameters`) and its dropdown left at "Click to set...", the page said "Command submitted" and the command received null *(probed 2.5.3.104, C-8 Pro, throwaway driver)*.
  - A `method` of `dump` answers success and runs nothing of the driver's, because Groovy's built-in `Object.dump()` takes the call; a command named `dumpRec` ran *(probed 2.5.3.102, C-8 Pro, throwaway driver)*.
- A device's invokable commands are listed in `GET /device/fullJson/{id}` in the top-level `commands[]` (each has `name`, `parameters`) *(probed 2.5.2.135)*.
- This is the **web-UI invocation channel**; its script-instance/binding lifecycle could differ from app- or Maker-API-driven calls. For production-representative behavior — and any test that cares about cross-invocation state — prefer the Maker API route `GET /apps/api/{appId}/devices/{deviceId}/{command}?access_token={token}`. (The two channels matched for command dispatch and binding persistence on firmware 2.5.0.143 — see [`hubitat-platform-notes.md`](hubitat-platform-notes.md).) *(probed 2.5.0.143)*

## Disable or enable a device


- `POST /device/disable` with a JSON body `{"id": <deviceId>, "disable": true|false}` is the Devices page's disable toggle *(source: vue-hub2.min.js, 2.5.2.139)*. It answered `{"result":false}` when it re-enabled a device, so read `disabled` from `GET /device/fullJson/{id}` to know the outcome *(probed 2.5.2.139, C-7, one call)*.
