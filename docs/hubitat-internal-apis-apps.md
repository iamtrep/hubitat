<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Hubitat internal APIs: apps, OAuth, Maker API and MCP

Installing and configuring app instances, export, import and clone, app status, access tokens, the OAuth endpoints and the cloud relay, the native MCP gateway and Maker API. The index of the internal API notes is [hubitat-internal-apis.md](hubitat-internal-apis.md).

`{hub_ip}` below is a placeholder for the hub's LAN address.

**Sections**

- [Install an app instance](#install-an-app-instance)
- [App configuration (add/remove devices, change settings)](#app-configuration-addremove-devices-change-settings)
  - [Climate scheduler JSON API](#climate-scheduler-json-api)
- [Export, Import and Clone of app instances](#export-import-and-clone-of-app-instances)
- [App instance status](#app-instance-status)
- [Visual Rule Builder 2.0 rules](#visual-rule-builder-20-rules)
- [App access tokens](#app-access-tokens)
- [App OAuth endpoint authentication (`Bearer` header)](#app-oauth-endpoint-authentication-bearer-header)
  - [Cloud relay response size limit](#cloud-relay-response-size-limit)
  - [Cloud relay connection lost](#cloud-relay-connection-lost)
- [Native MCP gateway (`/mcp`)](#native-mcp-gateway-mcp)
  - [Code tools](#code-tools)
  - [Event resources and request limits](#event-resources-and-request-limits)
- [Maker API specifics](#maker-api-specifics)
  - [Status codes](#status-codes)
  - [Device commands with arguments](#device-commands-with-arguments)
  - [Device events via Maker API](#device-events-via-maker-api)
  - [Maker API additions in 2.4.4](#maker-api-additions-in-244)

## Install an app instance


- `GET /installedapp/create/{appTypeId}` — creates an installed instance of an app type, returns the installed app ID *(probed 2.5.2.135)*
  - For a `singleInstance: true` type that already has an installed instance, it makes none: the 302 leads to that instance's configure page *(probed 2.5.3.147, C-8 Pro, a user app type with one installed instance)*. Whether an instance never saved counts has not been checked.
- `GET /installedapp/configure/{installedAppId}` — opens the configuration page for the instance *(probed 2.5.2.135)*
- Newly-created top-level instances are **not visible to `/hub2/appsList` until configured at least once.** Capture the new id from the `302 Location` header on the `create` response — don't poll appsList *(probed 2.5.2.135)*.

## App configuration (add/remove devices, change settings)


- `GET /installedapp/configure/json/{installedAppId}` — get full app config as JSON (inputs, settings, etc.) *(probed 2.5.2.135)*
- `POST /installedapp/update/json` — save app configuration. Content-Type must be **`application/x-www-form-urlencoded`** despite the `json` suffix; the `json` refers to the response format. Sending `application/json` returns HTTP 500 with no useful diagnostic *(probed 2.5.2.135)*.
- **Session cookie:** the hub sets a `HUBSESSION` cookie on its HTML pages, and on a hub without security POSTs work with no cookie *(probed 2.5.2.135, hub security off)*. With hub security on, log in and send the cookie with every request (`curl -c cookiejar -b cookiejar`) *(unmarked)*
- **Loopback bypasses hub security:** `http://127.0.0.1:8080` (same-hub app→app calls and `/installedapp/`, `/hub2/`, `/device/`, `/hub/*` from on-hub code) is NOT gated by hub security — only off-hub LAN-IP access is *(staff: [gopher.ny](https://community.hubitat.com/t/143694/10))*. Port 8080 on `127.0.0.1` also answers over plain HTTP when the hub is set to HTTPS only *(staff: [gopher.ny, 2.3.9.160 release notes](https://community.hubitat.com/t/138312/13))*. An on-hub integration hitting loopback needs no credential handling *(inferred: from the staff post above)*.
- **Detecting whether hub security is enabled — no credentials needed:** on-hub, `GET http://127.0.0.1:8080/logout` with redirects disabled. `Location: http://127.0.0.1:8080/login` means security is ON; any other target means OFF. The OFF case answers 302 to `/` *(probed 2.5.2.113)*;
  - the ON case is taken from thebearmay's Hub Information Driver v3, which ships this probe as its `securityInUse` attribute (`hubInfoV3.groovy`, `checkSecurity()`/`getSecurity()`, added v3.1.7) — not independently re-verified here *(community: [hubInfoV3.groovy](https://github.com/thebearmay/hubitat/blob/main/hubInfoV3.groovy))*.
  - It works from off the hub too, with no session: a secured hub answers `GET /logout` with 302 to `/login`, a hub without security with 302 to `/`, to `curl` from a LAN host and to another hub's `asynchttpGet` with `followRedirects: false` alike; the async call reports the 302 as an error (`hasError()` true, status 302) with its `Location` header *(probed 2.5.3.149, C-7, hub security on)* *(probed 2.5.3.151, C-8 Pro, hub security off)*.
  - `/hub2/hubData`, `/hub/edit` and `/hub2/appsList` also redirect to `/login` only on the secured hub, but answer with their content on the other *(probed 2.5.3.149, C-7, hub security on)* *(probed 2.5.3.151, C-8 Pro, hub security off)*.
  - An app config page therefore never needs to ask the user whether hub security is on, and — given the loopback bullet above — an app whose HTTP calls all target loopback needs neither the flag nor the credentials *(inferred: the `/logout` probe and the loopback bullet)*.
- `settings[{deviceInput}]` = comma-separated device IDs is the definitive device list *(probed 2.5.2.135)*
- A bare `{name}=value` (no brackets) returns `{"status":"success"}` but **persists nothing** — only the `settings[{name}]` bracket form sticks (keep the `.type` metadata bare alongside it) *(probed firmware not recorded, C-8 Pro)*.
- **Press an app's button input:** `POST /installedapp/btn`, form-encoded: `id` (installed app id), `name` (the button input's name), `settings[<name>]=clicked`, `<name>.type=button`. It calls the app's `appButtonHandler(name)`, so tests can drive in-hub apps without the UI *(probed 2.5.2.135)*.
- **Buttons inside paragraph HTML** (grids of `app-button-link` divs, as built-in apps draw them) may carry a `data-stateAttribute`; the page then adds `stateAttribute=<that value>` to the `/installedapp/btn` POST, and the app uses it to tell apart buttons that share a name (Thermostat Scheduler's heating and cooling cells are both named `Wake.1`, with `tsH` and `tsC`) *(source: /ui2/js/appUI.js, 2.5.2.129; probed 2.5.2.129)*.
  - A button without the attribute sends no `stateAttribute`; adding one anyway made toggle buttons do nothing. After the click, a button with class `submitOnChange` is followed by a form save without Done (next bullet).
- **Save-on-change** (an input with `submitOnChange`, or the save that follows such a button): the page POSTs the whole form to `/installedapp/update/json` exactly as for Done but **without `_action_update=Done`**, so `updated()` does not run. Use this form to drive an app's in-page editors. A Done save while a built-in app had an editor open left that app's page throwing on every render. Some inputs appear only after an earlier value is saved (a sunrise offset after choosing *Sunrise*), so set them in a second POST *(probed 2.5.2.129)*.
- The first Done (`_action_update=Done`) installs the instance and runs `installed()` even when the POST carries no setting at all: a bare Done, a label alone, an empty device input, and a Done on a page whose only input is a button each installed, with or without a `configure/json` read first *(probed 2.5.2.135, throwaway apps)*.
- An app that seeds repeating-row state in `installed()` (rows added by an add-row button, their ids kept in `state`) seeds it again on the first Done, which discards every add-row button press made before that save: the settings are stored but the rows are never read. Provision such an app in two passes: press the buttons, save, re-read the rendered inputs, press for the missing rows, save again, until the expected rows exist, and check the per-row output rather than `settings` *(probed firmware not recorded)*.
- A setting or the label left out of an `update/json` POST is **kept**, not removed, so a POST may carry only the settings it changes *(probed 2.5.2.135, throwaway app)*.
- The save does **not** check a device against the input's capability: a Virtual Contact Sensor POSTed into a `capability.switch` input was stored, the app subscribed to `switch` on it, and its page rendered without error. Validate before writing *(probed 2.5.2.129)*.
- A **disabled** app renders no inputs, but a save to it still applies: the setting changes. Its `updated()` does not run, so its subscriptions stay on the old devices, and enabling the app again does not run `updated()` either; only a Done save does *(probed 2.5.2.129, a Notifier)*.
- Not every built-in picks devices with a `capability.*` input. Groups and Scenes (Group-2.1) uses `enum` inputs (`bulbs`, `dimmers`, `switches`) whose options are `[{"<deviceId>": "<label>"}]` *(probed 2.5.2.129)*.
- **Disable or enable an installed app:** `POST /installedapp/disable` with JSON `{"id": <appId>, "disable": true|false}` → `{"result":true}`; `/hub2/appsList` then shows `disabled`. This is the Apps page's own call (`/ui2/js/vue-hub2.min.js`) *(probed 2.5.2.133–2.5.2.135; source: vue-hub2.min.js, 2.5.2.129)*.
  - `result` repeats the `disable` value that was sent (`true` for a disable, `false` for an enable, `false` when `disable` is missing, `true` for `"true"`), also for an id that does not exist (still 200), for an id sent as text and when the app was already in that state; a missing `id` also answers 200 and changes nothing *(probed 2.5.2.135, C-8 Pro)*.
    - A GET answers 404, and a form body or invalid JSON answers 500; an empty body answers `{"result":false}`.
- **A disabled app**: what its code misses is in the [platform notes](hubitat-platform-events-state.md#events). A Done on a disabled app saves its settings and marks the app installed but runs neither `installed()` nor `updated()`; the first Done after enabling runs `updated()` *(probed 2.5.2.135, C-8 Pro, throwaway app)*.
- **Create a child of a built-in parent app** (a new Thermostat Scheduler, Rule, ...): `GET /installedapp/createchild/{namespace}/{appName}/parent/{parentAppId}` (e.g. `hubitat/Thermostat%20Scheduler%202.0/parent/{parentAppId}`) → 302 to `/installedapp/configure/{newId}`. The new instance has no subscriptions until its page is saved with Done *(probed 2.5.2.135)*.
  - The same endpoint creates a child of a user app; the parent page's `app(...)` input shows in `configure/json` as a body element `{element: "app", type: "app", multiple, name, appName, namespace, title, appId, nameHashCode}`.
  - The new child is not installed and has no label (`null`), but it is listed under its parent in `/hub2/appsList` at once with `name: ""`; each level of that tree is ordered by label, then id. Its Done runs its `installed()`. `/installedapp/create/{childAppTypeId}` instead makes an orphan: a top-level instance whose `parent` is null.
- **Dynamically-added input rows must be seeded first** by POSTing the add-button via `/installedapp/btn` (fires `appButtonHandler`, whose `state` write persists). A dynamicPage only *declares* its grown inputs once `state` holds their ids, so until the row exists, a settings POST for it is silently dropped. (Sub-page inputs: see the sub-page bullet below.) *(probed firmware not recorded, C-8 Pro)* A `state` write made while the page renders persists too ([platform notes](hubitat-platform-notes.md), "App page rendering") *(probed 2.5.2.135–2.5.3.102, C-8 Pro, throwaway app)*.
- A **device multi-select** input (`capability.X`, `multiple: true`) needs `{name}.multiple=true` sent on the POST — without it the input stores `multiple:false`, so only the FIRST device id's subscription arms even though all ids look bound (`settings` show every device, but `eventSubscriptions` covers one). Multiple ids go comma-joined in one `settings[{name}]=id1,id2,id3` field, not repeated keys *(probed firmware not recorded, C-8 Pro)*.
- Each input sent carries `{name}.type`, `{name}.multiple` and `settings[{name}]` *(unmarked)*
- To clear a device multi-select, POST `settings[{name}]` empty, with `{name}.type`, `{name}.multiple=true` and `deviceList={name}`: the setting becomes null. Leaving the field out keeps the devices picked *(probed 2.5.2.139, C-7, own app instance)*.
- Bool inputs need no `checkbox[{name}]=on`: `settings[b1]=true` with `b1.type=bool` alone stored `true`, a later `false` stored false, and `checkbox[b1]=on` alone changed nothing *(probed 2.5.2.135, throwaway app)*
- Enum-multiple inputs: send a **JSON array string** — `["Events","Actions"]`, `[]` for empty. A comma-joined value (`x,y`) is stored as that literal text *(probed 2.5.2.135, throwaway app)*
- Label input needs both `label.type=text` and `label={app label value}` *(probed firmware not recorded)*
- Required POST fields (confirmed from HAR): `id`, `version`, `currentPage`, `formAction=update`, `url` (full configure URL), `pageBreadcrumbs=%5B%5D`, `referrer`, `_action_update=Done`, `_cancellable=false` — `_cancellable` is the one that matters: a Done without it answers a 500 error page, saves the label and leaves the app uninstalled *(probed 2.5.2.135)*
- `appTypeId` and `appTypeName` may be omitted on updates (were empty in HAR) *(probed firmware not recorded, HAR)*
- Label inputs use `app.label` value (NOT from `settings` object) *(probed 2.5.2.135)*
- A page with no `label` element still takes a `label` field in the `update/json` POST: the instance is labelled, and the `installed()` that first Done runs already reads the new `app.label` *(probed 2.5.2.135, throwaway app)*.
- Null settings values should be sent as `[]` (not empty string) **for fields without a `type`**. For typed fields, omit the field or send its default: a typed setting given `"[]"` stores the literal string, and Groovy arithmetic on it then hits string repetition and crashes (`Long.minus(String)`) *(probed firmware not recorded)*.
- The null twin of that: an optional input (a `capability.*` device input, say) can sit in the app's settings as JSON null once its input has rendered. Posting the literal `None` for it (`settings[X]=None`) returns a bare HTML 500 and `updated()` never runs, so nothing is logged. It shows one run late, since the first save of a fresh instance succeeds. Test a value for null, not for the key's presence *(probed firmware not recorded)*.
- Success response: `{"status":"success","location":"/installedapp/list?section=apps"}` *(probed 2.5.2.135)*
- A page declared with `install: false` does not stop a Done POST: a fresh instance whose only page had `install: false` was installed by the POST *(probed 2.5.2.135–2.5.3.102, C-8 Pro, throwaway app)*.
- The page posts its `returnPath` as a hidden form field (`returnPath`, with `donePage`). On Done the reply's `location` is that `returnPath` when it is a hub-local path starting with `/` (`/device/list`). `"list"`, an absolute URL (`https://example.com/x`), a protocol-relative URL (`//example.com/x`) and a path without the leading slash (`device/list`) give `/installedapp/list?section=apps`. `donePage` does not change the reply's `location` *(probed 2.5.2.135–2.5.3.102, C-8 Pro, throwaway app)*.
- Sub-page settings are POSTable through the same endpoint. Read the page with `GET /installedapp/configure/json/{id}/{page}`, then POST that page's inputs with `currentPage={page}`, `pageBreadcrumbs=["mainPage"]` and the page name at the end of `url` (`/installedapp/configure/{id}/{page}`). Save one page per POST; a save with `_action_update=Done` runs `updated()`, so re-read the next page before saving it *(probed 2.5.2.129)*, while a sub-page save without it stores the settings and runs neither `updated()` nor `initialize()` *(probed 2.5.2.135, throwaway app)*.
- **`href` params over HTTP.** To open an app page with params, the `update/json` POST carries `_action_href_<name>|<page>|<n>` and also `params_for_action_href_<name>|<page>|<n>` set to `encodeURIComponent(JSON.stringify(params))`. Without the second field the target page gets no params, and the response echoes `paramsForPage`. Query params on `configure/json/<id>/<page>?ieee=…` are not passed to the page *(source: /ui2/js/main.js, 2.5.2.139; probed 2.5.2.139)*.
- **href params stay with the app until a page is left.** After an href POST, a later `GET /installedapp/configure/json/{id}` calls the main page with those params too, and a `mainPage()` declared without a parameter fails with `No signature of method: java.lang.String.call() is applicable for argument types: (java.util.HashMap)` in `configPage.error`. A POST from the sub-page with `_action_next=Next` (its `nextPage`, as the page's Next button sends) clears them, and then the main page renders normally *(probed 2.5.3.107)*.
- **An app error never reaches the HTTP reply.** *(probed 2.5.2.135, throwaway probes)*
  - When `installed()` or `updated()` throws during a Done save, `update/json` still answers `{"status":"success","location":"/installedapp/list?section=apps"}`; a throwing `appButtonHandler` still gets `{"status":"success"}` from `/installedapp/btn`; a driver command that throws still gets `{"success":true,"message":null}` from `/device/runmethod`, and a device whose `installed()` throws is still created (`/device/save` redirects to its page).
  - The only trace is one `error` line on the log socket and in `/logs/past/json`: `java.lang.IllegalStateException: <message> on line N (method installed)`, so a client that must know watches the log socket for that line.
  - A driver command that threw `SocketTimeoutException` from a sync `httpPost` also got `{"success":true,"message":null}`, 10.1 s after the call, so the reply waits for the command to finish *(probed 2.5.3.146, C-8 Pro, driver against a LAN test server)*.
- **A page that throws still answers 200.** When a page method (`page(name:)` + `dynamicPage`) throws, `configure/json` carries a `configPage` with no sections, `title`, `install` and `uninstall` null/false, `content` set to the page name, and `error` holding the exception's message alone (no class, no line); `removeButton` is false *(probed 2.5.2.135)*.
  - When a static page body (`page(...) { ... }`) throws, the reply has no `configPage`, `removeButton` or `pageType` at all. The log line names the page method, or `(method run)` for a static page.
  - An app whose `preferences {}` declares nothing gets `configPage: {sections: [], defaults: true}`, `pageType: "preferences"`, `doneButton` and `defaultFields` true, and no `app` block.
- `statusJson` `appSettings` show a device input's `value` as null, its ids being in `deviceIdsForDeviceList`, and an enum or mode list as JSON text (`["a","c"]`); `configure/json` `settings` shows the list as a List when the setting is multiple and as the JSON text when it is not. The row order is not stable between reads. A `decimal` setting saved as `2.5` reads as a Double in the app, a `number` as a Long *(probed 2.5.2.135)*.
- `statusJson` rows: a `subscribe(location, "mode", ...)` made without options shows `type: "LOCATION"`, `typeId: 1`, `typeName` the location name and `filter: "false"`; a `runIn` job shows `schedule: "Once"` and `nextRunTime` as `2026-10-13T10:55:12+0000` (UTC). Key order: `handler, subscriptionData, type, filter, typeName, typeId, name` and `handler, nextRunTime, schedule, status, prevRunTime` *(probed 2.5.2.135)*.

### Climate scheduler JSON API

The built-in Climate Scheduler app (behaviour in [built-in apps](hubitat-builtin-apps.md#climate-scheduler)) keeps its configuration in one JSON document, not in app settings *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*.

- Its app page is a redirect: `/installedapp/configure/json/{id}` returns a `mainPage` with one paragraph, `<script>window.location.href='/app/climateScheduler/{id}';</script>`, and that hub page sets `globalCurrentVueUIPage = 'climateScheduler'` and `window.HubitatClimateSchedulerAppId` *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*.
- `GET /app/climateSchedulerJson/{installedAppId}` returns `{document, revision, status}`. A `POST` of JSON `{document, revision}` to the same path saves, and answers `{success: true, document, revision, status}`. A save with an old `revision` is refused with HTTP 200 and `{success: false, errors: ["Settings changed. Reload before saving."]}`. A new instance starts at revision 0 *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*.
- `document` keys: `version` (1), `unit`, `season` (`off`, `heat`, `cool` or `auto`, one for the whole app), `areas[]` (`id`, `name`, `scheduleId`, `thermostats[]` of `{deviceId, heat, cool}`, `limits`), `schedules[]` (`id`, `name`, and per season `{split, single[], weekday[], weekend[]}` of periods `{name, time "HH:mm", temperature}`, `auto` periods with `heat` and `cool`) and `fanGroups[]` (`id`, `name`, `areaId`, `devices[]`, `heat`, `cool`, `start`, `stop`) *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*,
  - plus `ceilingFans[]` *(probed 2.5.3.124, C-8 Pro)*.
  - Device ids are strings. A new instance's document has one area, one schedule with four periods per season (06:00, 08:30, 16:30, 21:00) and a "Booster fans" group *(probed 2.5.3.124, C-8 Pro)*.
- `limits` is `{enabled, heatMax, coolMin, manual, outside, recheck, log}`, by default off, 20 and 22 °C, `manual: "next"`, `outside: "limit"`, `recheck` true, `log` false. The page labels `manual` "Keep until the next scheduled change" or "Keep for up to 2 hours", `outside` "Use the closest allowed temperature" or "Use the scheduled temperature", `recheck` "Check limits every 5 minutes" and `log` "Log temperature corrections" *(probed 2.5.3.124, C-8 Pro; source: vue-hub2-climate-scheduler.min.js, 2.5.3.107–2.5.3.124)*.
- `status` holds `lastRun`, `errors[]`, `requests` keyed `<deviceId>:<duty>` (`target`, `reported`, `attempts`, `nextRetry`, `status` such as `confirmed`), `periods` keyed the same way (values like `heat:2026-318-06:00`, with the day of the year), `holds`, `fans` and `devices[]` with each thermostat's readings *(probed 2.5.3.107–2.5.3.124, C-8 Pro)*. `requests` entries also carry `duty` and `deviceId`, `devices[]` entries `switchState`, `speed`, `direction` and `supportedThermostatModes`, and there is a `ceilingFans` key *(probed 2.5.3.124, C-8 Pro)*.

## Export, Import and Clone of app instances


The App Status page's Export/Import/Clone button opens a hidden built-in app, "Export/Import/Clone" (`classLocation: appCloner`). Like Swap Apps Device, it is an ordinary app page, driven with `update/json` and `/installedapp/btn` as in [App configuration](#app-configuration-addremove-devices-change-settings), so the whole flow works over HTTP. It copies one app instance; for the whole hub see [Hub database backups](hubitat-internal-apis-admin.md#hub-database-backups) *(probed 2.5.2.129)*.

- **Open:** `GET /installedapp/sysAppApi/appCloner/app/{appId}` → 302 to `/apps/api/{clonerId}/app/{appId}?access_token=…`, whose GET selects `{appId}` and redirects to `/installedapp/configure/{clonerId}/main`. Each open creates a new cloner instance and deletes the previous one. The page is `main`, so `configure/json/{clonerId}` without a page name is a 404 *(probed 2.5.2.129)*.
- **Export:** press `exportRuleButton`, then read `configure/json/{clonerId}/main`: the `download-text` input `ruledownload` carries the export in `filecontent`. There is no download URL *(probed 2.5.2.129)*.
- **File name step:** when the app's label carries an HTML status badge (Rule Machine's red "Required Expression false", "Paused", "Stopped"), the page after `exportRuleButton` shows a text input `fileName` and no file. Saving `fileName` (save-on-change) returns the page with `ruledownload` in that POST's response; a later GET shows the plain page again. Seen on two rules, one with a Required Expression and one stopped without one *(probed 2.5.2.129)*.
- **Format:** JSON with `deviceReplacements` (`{oldId: {deviceName, deviceLabel, deviceTypeName, deviceTypeNamespace}}`), `appReplacements` (app type, label, parent, `childApps` by id and label) and `appData` (`{appId: {state, appSettings, subscriptions}}`). It holds one app: a parent's export names its child apps but carries none of their settings or state. Child devices and scheduled jobs are not exported. Multi-select enum values are double-escaped (`"[\\"Events\\",…]"`), so the file is not strict JSON; the importer still restores them correctly *(probed 2.5.2.129)*.
- **Import:** save the file text as `settings[ruleUpload]` (`ruleUpload.type=file-text`) on page `main` without Done, then POST the field `_action_href_name|importRule|55` to open `importRule`. It has `newName{oldAppId}` and one `dev{oldDeviceId}` input per exported device, prefilled with the same id. `importNow` appears after one save-on-change of that page (the browser's `changeSubmit` script). As with Swap Apps Device, the button only arms the import and **the next render runs it**. A later render does not import again (`state.imported`) *(probed 2.5.2.129)*.
- **Result:** a new instance with the same settings, `state` (plus `clonedName`) and subscriptions; a child app attaches under its original parent. A remapped `dev{id}` rewrites the setting and its subscription. The lifecycle runs twice, before and after `state` is restored, and the app acts at once on the restored runtime state: an HFC import whose state said it owned the fan turned the fan off within 2 s *(probed 2.5.2.129)*.
- **Restore** (`_action_href_name|restoreApps|55`, button `restoreNow`, runs on the next render) works only when the exported app id no longer exists. It keeps the label and offers no device remap. The app returns under a **new id**, so references to the old id stay broken *(probed 2.5.2.129)*.
- **Clone:** press `cloneRuleButton`, then open `importRule` and continue as for an import. One press in the `settings[cloneRuleButton]=clicked` form did nothing; a repeat with `cloneRuleButton=clicked` worked. The cause was not isolated *(probed 2.5.2.129)*.
- **From app code, without that page:** an installed child app's handle has `exportAppData(List<Long> ids)` and `importAppData(String json)` *(probed 2.5.3.161, C-8 Pro, throwaway apps)*.
  - Get the handle with `getChildAppsByParentId(parentId)`. Only built-in child apps answer: Rule Machine rules and Notifiers did, for any app id on the hub, a custom parent app included; three children of custom apps returned null. `app` itself returned null, and `getAppByAppId()`'s object has no such method *(probed 2.5.3.161, C-8 Pro, throwaway apps)*. A disabled child also returns null *(community: [kingpanther13](https://github.com/kingpanther13/Hubitat-local-MCP-server/blob/main/resources/hub2-source/README.md))*.
  - The export is the JSON of the page's file, holding exactly the ids given: name the child apps too *(probed 2.5.3.161, C-8 Pro, throwaway apps)*.
  - The import returns `{newDeviceList, newAppList, newAppMap}` and creates the apps at once. The label comes from the row's `appLabel` *(probed 2.5.3.161, C-8 Pro, throwaway apps)*.
  - **Set `useThisDeviceId` in each `deviceReplacements` entry.** The device that had it was kept; the one without it was replaced by a new virtual device *(probed 2.5.3.161, C-8 Pro, throwaway apps)*.
  - Importing a child alone created a new parent instance beside the existing one, for a parent type that allows several *(probed 2.5.3.161, C-8 Pro, throwaway apps)*.
  - A copy of a stopped rule runs, and a copy of a disabled app is enabled; a pause is kept *(community: [kingpanther13](https://github.com/kingpanther13/Hubitat-local-MCP-server/blob/main/resources/hub2-source/README.md))*.
- Not tested: import onto another hub, an import whose app type is missing, and single-instance apps *(inferred: what the 2.5.2.129 tests left out)*.

## App instance status


- `GET /installedapp/statusJson/{id}` is the App Status page as JSON *(probed 2.5.2.135)*:
  - `installedApp` (`id`, `appTypeId`, `label`, `parentAppId`, `disabled`, `singleThreaded`, `restrictedModes`, `version`, …), `appSettings[]` (`name`, `type`, `value`, `multiple`, `deviceIdsForDeviceList`),
  - `eventSubscriptions[]` (`name`, `handler`, `filter`, `subscriptionData`, `typeName`; `null`, not `[]`, when the app has none), `scheduledJobs[]` (`handler`, `schedule`, `nextRunTime`, `prevRunTime`, `status`), `appState[]` (`name`, `type`, `value`), `childAppCount`, `childDeviceCount`,
  - `childDevices[]`, plus `tempSettings[]` and `tempState[]`.
  - An `eventSubscriptions[]` entry also has `type` (`LOCATION` or `DEVICE`) and `typeId` (`1` or the device id), in subscription order *(probed 2.5.3.133, C-8 Pro, throwaway app)*.
    - `typeName` is the location's name or the device's name (a device with no label), `name` the attribute or event as subscribed (`switch.on`), `subscriptionData` Java's text of the Map (`{k=1}`) or null, and `filter` a String: `"false"` for every location subscription, `filterEvents: false` or not, and for a device one made with `filterEvents: false`, `"true"` for a device one without options.
  - A `childDevices[]` entry carries only `id` and `name` (the label), no DNI *(probed 2.5.2.139, C-7)*.
    - In an app, `state` and `atomicState` share one keyspace, so `appState` has one row per key and no marker for the store ([platform notes](hubitat-platform-notes.md)).
- **An id that is no app.** `GET /installedapp/statusJson/{id}` answers 404 with `{"userMessage":"This app could not be found. Refresh the Apps list and try again."}` (`application/json`), for a deleted app and for an id that never existed *(probed 2.5.3.140, C-8 Pro, throwaway apps)*.
  - It answered 200 without an `installedApp` *(probed 2.5.2.135; false 2.5.3.140)*,
  - so a client that tests for a deleted app must accept both *(probed 2.5.3.140, C-8 Pro)*.
    - For an id that never existed, `GET /installedapp/configure/json/{id}` answers 404 with an HTML page, `GET /installedapp/configure/{id}` 200 with an HTML page, `GET /installedapp/delete/{id}` 200 with `{"success":false,"message":"App not found"}`, and `POST /installedapp/btn` 404 with `{"status":"error"}`.
- Every `scheduledJobs` row, in `statusJson` and in a device's `/device/fullJson`, also carries `id`. In `statusJson` it is null, for cron and one-shot jobs alike. In `fullJson` it is the job's key as group.name: the `runIn` whose handle is `{handler}|dev{deviceId}Once` lists as `dev{deviceId}Once.{handler}` *(probed 2.5.3.133, C-8 Pro, throwaway app and driver)*. The rows had no `id` key on 2.5.2.135 *(false 2.5.2.135)*.

## Visual Rule Builder 2.0 rules


- `GET /app/createVisualRuleBuilder20Rule` creates a rule and redirects to its editor *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
- `GET /app/ruleBuilder20Json/{id}` answers `name`, `revision`, `rulePaused`, `ruleJson`, `graphDocument`, `runtimeGraph`, `validationErrors`, `validationIssues` and `ruleApps` *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
- `POST /app/ruleBuilder20Json/{id}` takes `{name, ruleJson}`, where `ruleJson` is the graph as a JSON string. Any other body is stored as an empty rule *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
  - **`success: true` does not mean the rule runs.** An invalid graph is stored with `activatedSuccessfully: false` and its `validationErrors` *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
  - **Saving an invalid graph over a running rule stops it:** its subscriptions were gone and its trigger did nothing *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
- `GET /app/ruleBuilderPause/{id}/{true|false}` pauses and resumes. `GET /app/ruleBuilderRun/{id}` is the page's "Run actions now"; on a paused rule it answered `success: true` and ran nothing *(probed 2.5.3.161, C-8 Pro, throwaway rule)*.
- `GET /app/ruleBuilderJson/{id}` is not limited to visual rules: for an unrelated app it returned that app's raw `state` *(probed 2.5.3.161, C-8 Pro, throwaway app)*.
- The hub publishes the graph format as the MCP resource `hubitat://vrb2/schema` *(community: [kingpanther13](https://github.com/kingpanther13/Hubitat-local-MCP-server/blob/main/resources/hub2-source/README.md))*.

## App access tokens


- **Preferred: `GET /installedapp/statusJson/{id}` → `appState[]`, the entry named `accessToken`.** A structured field, no HTML parsing. This is not Maker-API-specific — it works for any app instance, because `createAccessToken()` stores the token in `state.accessToken`. On a Maker API instance and a custom app, the token read this way authenticates the app's endpoints *(probed 2.5.2.113 and 2.5.2.135)*.
- The entry is **absent** for an app that never called `createAccessToken()` (no OAuth endpoints), so treat a missing `accessToken` as "this app has no endpoints", not as a read failure *(probed 2.5.2.135)*.
- Fallback: the token is also embedded in HTML links inside `configPage.sections[].body[]` paragraphs — look for `description` fields containing `access_token=`. Example: `<a href='http://{hub_ip}/apps/api/{id}/devices?access_token={TOKEN}'>`. Use this only if `appState` is unavailable; it breaks whenever the app's config page markup changes *(probed 2.5.2.135)*.
- The token is **not** in `settings` *(probed 2.5.2.135)*.

## App OAuth endpoint authentication (`Bearer` header)


Every app OAuth endpoint (`/apps/api/{appId}/{path}` — Maker API and any custom Groovy app with a `mappings` block) accepts the token as an **`Authorization: Bearer {TOKEN}` header** instead of the `?access_token={TOKEN}` query parameter *(probed 2.5.1.183, 2.5.2.113 and 2.5.2.135)*. Prefer the header: a query-string token lands in hub and proxy access logs, DNS/filtering logs, browser history, and outbound `Referer` headers, and on the cloud relay it crosses the public internet in the URL *(inferred: where a URL is logged and sent)*.

This is enforced by the platform's OAuth filter, not by app code — a rejected request never reaches the mapped handler and returns `401` with an XML body, `<oauth><error_description>null</error_description><error>invalid_token</error></oauth>`, rather than the JSON `AppException` shape an app-level error produces *(probed 2.5.1.183, 2.5.2.113 and 2.5.2.135)*.

Measured against both a Maker API instance and a custom app's own endpoint *(probed 2.5.2.113, C-8 Pro, hub security off; probed 2.5.1.183, C-7, hub security on)*:

| Request | Result |
|---|---|
| `?access_token={TOKEN}` | 200 |
| `Authorization: Bearer {TOKEN}`, no query param | 200 |
| `Authorization: Bearer {WRONG}` | 401 |
| no auth | 401 |

Scope of the behavior:

- Applies to **POST as well as GET** — a POST carrying only the header to a GET-only path returns `405 Method Not Allowed` (auth passed, routing failed), while the same POST with no auth returns `401` *(probed 2.5.2.113 and 2.5.1.183)*.
- Applies to the **cloud relay** (`https://cloud.hubitat.com/api/{hubUID}/apps/{appId}/{path}`) identically. This is where the header matters most *(probed 2.5.2.113 and 2.5.1.183)*.
- Independent of hub security — app OAuth endpoints never consult the hub login session *(probed 2.5.2.113 and 2.5.1.183)*.
- The local OAuth API (`/apps/api/<id>/...`) sends **no CORS headers** and does not support preflight: a cross-origin `GET` returns `200 OK` with no `Access-Control-Allow-Origin`, and an `OPTIONS` preflight returns `405 Method Not Allowed` *(regression 2.5.2.129–2.5.3.102, apps/tests/test-architecture-claims.sh)*.
  - This is browser-enforced, so a page served by one hub cannot *read* another hub's API response, while `curl` and server-side calls are unaffected. The architectural consequence is in [`ARCHITECTURE.md`](../ARCHITECTURE.md) ("Cross-origin (CORS) and multi-hub browser clients") *(spec: [Fetch standard, CORS protocol](https://fetch.spec.whatwg.org/#http-cors-protocol))*.

Three traps:

- **The scheme is case-sensitive before 2.5.2.120.** On earlier firmware only exactly `Bearer` authenticates; `bearer` and `BEARER` both return 401 *(probed 2.5.2.113)*.
  - This is off-spec (HTTP authentication schemes are case-insensitive tokens), so an HTTP client or gateway that normalizes the scheme's case will break the request *(spec: [RFC 9110 §11.1](https://www.rfc-editor.org/rfc/rfc9110#section-11.1))*.
  - From 2.5.2.120 the match is case-insensitive, locally and through the cloud relay *(false 2.5.2.113, local; probed 2.5.2.135–2.5.3.107, local; probed firmware not recorded and 2.5.3.107, local and cloud relay)*.
    - Send exactly `Bearer` while any target hub runs older firmware.
- **No other form works.** A bare `Authorization: {TOKEN}` with no scheme, and `X-Auth-Token: {TOKEN}`, both return 401 *(probed 2.5.2.113 and 2.5.1.183; probed 2.5.2.135–2.5.3.107)*.
- **The query parameter wins when present.** Wrong query param + correct header → 401; correct query param + wrong header → 200. The header is consulted only when `access_token` is absent from the URL, so a header cannot override a stale token left in a URL *(probed 2.5.2.113 and 2.5.1.183; probed 2.5.2.135)*.

- Re-measured on 2.5.2.135 against a custom app (throwaway probe): the rules above hold, and the filter takes the `access_token` *parameter*, so a form-encoded POST body field works like the query (the query's value wins when both are present), while a JSON body field does not count. An empty `?access_token=` falls through to the header *(probed 2.5.2.135, throwaway app)*.
  - The 401's `error_description` is the `access_token` parameter as sent (empty when empty) and `null` when there was none, including for a wrong Bearer token. An app id that does not exist answers `404` `{"error":true,"type":"AppException","message":"Not Found"}` before any token check.
  - Full routing and render rules: [`hubitat-platform-notes.md`](hubitat-platform-notes.md) ("App endpoints and child apps").

- **The token parameter can be followed by any text the caller appends, if a parameter name comes after the token.** With a URL that ends `?access_token=<token>&x=`, the request `…&x=/property/datapoint.json?cmd_id=1&status=200` passes the filter and reaches the endpoint's base path *(probed 2.5.3.124, C-8 Pro, throwaway app)*.
  - The handler gets `params.x` as `/property/datapoint.json?cmd_id=1`, the second `?` kept as text, and `params.status` as `200`. So a client that only appends a path to a base URL it was given can call an app endpoint.
  - Text appended straight after the token (`?access_token=<token>/key_exchange.json`) makes the whole value the token: 401, with that value echoed in `error_description`. A matrix parameter (`;access_token=<token>` in the path) is not read: 401.

The Maker API settings page shows the header form: each endpoint example has a `curl -H "Authorization: Bearer <token>"` line beside the `?access_token=` URL, for the local and the cloud URLs *(probed 2.5.3.107, Maker API settings page)*. The docs2 Maker API page mentions no `Authorization` header or Bearer token *(absent 2.5.2.135)*, and nothing documents it for other apps' endpoints, so code for those should keep the query-param form as a fallback *(inferred: from the above)*.

### Cloud relay response size limit

The relay carries responses over AWS IoT Core MQTT, whose publish payload limit is 128 KB and not adjustable *(spec: [AWS IoT Core quotas](https://docs.aws.amazon.com/general/latest/gr/iot-core.html), "MQTT payload size"; staff: [gopher.ny](https://community.hubitat.com/t/119869/15))*.

Measured with a throwaway app returning a `text/plain` body: bodies up to 127,831 bytes returned 200 and from 127,845 bytes `504` with body `No response from hub` after about 10 s. About 3.2 KB of the 131,072-byte payload goes to the relay's own envelope. The relay does not compress, and an `Accept-Encoding: gzip` request header made no difference *(probed 2.5.2.134, throwaway app)*. Cloud clients that read large lists (Maker API `/devices/*`) must page or slim the response.

- **An app can have its response compressed and so pass more than the limit.** `render(gzipContent: true, …)` makes the hub gzip the body, String or `byte[]`, when the caller sent `Accept-Encoding: gzip`, as browsers do; the relay then delivers gzip bytes with `Content-Encoding: gzip`, and the limits below are the same *(probed 2.5.3.133, C-8 Pro, throwaway app)*.
  - For a caller that did not send that header the option does nothing: a String body arrives plain and a `byte[]` body as base64 text.
  - The app can also gzip the body itself, which does not depend on the caller: a handler that returns `render(headers: ["Content-Encoding": "gzip"], data: <byte[] of the gzipped body>)` is delivered by the relay as those bytes, with the `Content-Encoding: gzip` header and a `Content-Length` of the compressed size, whether or not the client sent `Accept-Encoding`.
  - A 1,000,000-byte text body that gzipped to 47,230 bytes came back whole. Chrome decodes it as any gzipped response: a 400 KB `text/html` page sent this way rendered and ran its script, loaded in an iframe from the relay URL.
  - The limit then applies to the compressed bytes at base64 size: a 95,725-byte gzip body returned 200 and a 95,895-byte one the same `504`, which is the plain limit times 3/4. A body that does not compress, as an image, is limited to its own size: 95,700 random bytes passed and 95,800 failed.
  - The hub's gzip shrank real HTML and JavaScript files of 450 to 550 KB by a factor of 3.2 to 3.7, to 139 to 151 KB, so none of them passed; a 333 KB JSON file shrank by 10 and did.
  - A few requests for bodies of 20 KB and more, all under the limit, ended early on the client side, with the connection closed before any response or partway through the body; the same request repeated at once succeeded, so a cloud client should retry.
  - Two forms that do not work over the relay: a `byte[]` body without the `Content-Encoding` header arrives as the base64 text of the bytes, and a String body with the header arrives uncompressed with the header still set, which a client cannot decode.
  - The same handler called on the LAN: [`hubitat-platform-notes.md`](hubitat-platform-notes.md) ("App endpoints and child apps").

- **The limit counts a String body as JSON string text, so some characters cost more than one byte.** Printable ASCII (32 to 126) costs 1 byte each, except `"` and `\`, which cost 2, as do tab and line feed. Other control characters, DEL (127) and characters from U+00A0 to U+00FF cost 6 *(probed 2.5.3.133, C-8 Pro, throwaway app)*.
  - Limits measured per class: 127,800 lowercase letters passed and 127,900 failed; 63,800 `"` passed and 64,200 failed; 21,200 passed and 21,400 failed for each of control characters 14 to 31, DEL, and U+00A0 to U+00FF. Every class arrived intact, NUL included, non-ASCII as UTF-8.
  - So a body of mixed text passes somewhat less than 127.8 KB, and 93 characters are free of extra cost. The encoding of a `byte[]` body is the hub's and takes no option.

An app that encodes binary itself for a script client can reach about 81% of the limit with a 91-character alphabet that leaves out `"` and `\`, against 75% for base64 *(inferred: log2(91)/8 from the costs above)*.

### Cloud relay connection lost

- **The hub reports a lost relay connection in `/hub2/hubData`.** `alerts.alertItems[]` holds `{key: "CLOUD_UNAVAILABLE", message: "Cloud connection is unavailable.", dismissible: false, detailed: false, version: null}`, the same text is in `alerts.headerMessages[]` and `alerts.alertMessages.CLOUD_UNAVAILABLE`, and the item is gone once the connection is back *(probed 2.5.3.102, C-8 Pro)*.
- **The relay answers `504` with body `No response from hub` after about 10 s**, the same reply as an oversized response, so a 504 alone does not say which. A request to an app id that does not exist (`/api/{hubUID}/apps/999999/…`) tells them apart without a token: a connected hub answers `404` `{"error":true,"type":"AppException","message":"Not Found"}` in under a second *(probed 2.5.3.102–2.5.3.114, C-8 Pro, disconnected; probed 2.5.2.135–2.5.3.114, C-8 Pro and C-7, connected)*.
- **Only inbound requests fail.** While the relay was down, `GET /hub/cloud/checkForUpdate` still answered. The connection dropped a few hours after boot (about 5 h on 2.5.3.102, within 6.5 h on 2.5.3.114) with no hub event and nothing in `/logs/past/json`, and did not come back on its own *(probed 2.5.3.102–2.5.3.114, C-8 Pro, two occurrences)*.
  - Unplugging the Ethernet cable for 10 s did not restore it; a reboot did, at once, on both builds. On 2.5.3.114 a second C-8 Pro on the same LAN and build, booted the same minute, stayed connected, so watch for it by polling `hubData` or the relay; no event announces it.

## Native MCP gateway (`/mcp`)


The firmware serves an MCP gateway at `http://{hub_ip}/mcp`: Streamable HTTP with JSON-RPC and Bearer authentication *(probed 2.5.1.131)*. `Mcp-Session-Id` is enforced, subscriptions use the GET SSE stream, and the `/mcpsocket` websocket is gone *(probed 2.5.1.131)*. The path is not relayed by `cloud.hubitat.com` *(probed 2.5.2.116)*.

- A cold POST to `/mcp` without `Mcp-Session-Id` is answered 400 *(probed 2.5.1.131)*.
- `list_events` returns device events only, paged by `pageSize` (up to 100) and `cursor`. Each event has `id`, `deviceId`, `name`, `value`, `unit`, `descriptionText` (may be null), `date` (ISO 8601, UTC) and `type` (null). `list_device_events` is the one-device variant *(probed 2.5.3.111, C-8 Pro)*.
- `list_hub_events` carries `update`, `systemStart` (the build string in `value`), `manualReboot`, `lowMemory`, `localBackup`, `zigbeeStatus` and other hub events, so it is the gateway's way to read the firmware build. `get_hub_diagnostics` has uptime, last reboot, memory, CPU, radio status, cloud and backup fields, but no firmware version *(probed 2.5.3.111, C-8 Pro)*.
- `list_location_events` returns sunrise and sunset and events sent with `sendLocationEvent`; their names are not filtered against a list *(probed 2.5.1.125)*.
- The gateway has no hub variable tool. It has Visual Rule Builder 2 list, get and validate tools, plus create and update, and an update takes the `revision` that `get_rule` returned. Resources include `hubitat://vrb2/schema`, `hubitat://vrb2/rules`, `hubitat://events`, `hubitat://events/devices`, `hubitat://events/hub` and `hubitat://events/location`. `resources/templates/list` answers JSON-RPC error -32601 *(probed 2.5.3.111, C-8 Pro)*.

### Code tools
<!-- evidence: probed 2.5.2.134, throwaway app and driver -->

The gateway reads and replaces user Groovy code:

- `hubitat_list_{app,driver,library}_code` is paginated (`pageSize` up to 100, `nextCursor`), `hubitat_get_*_code` returns `id`, `name`, `namespace`, `version` and `source`, and `hubitat_update_*_code` takes `id`, `version`, the full `source` and `allowSensitive: true`. `id` is the code record id. There is no create or delete *(probed 2.5.2.134; false 2.5.3.111)*.
- From gateway 0.1.6, `hubitat_create_app_code`, `hubitat_create_driver_code` and `hubitat_create_library_code` take `source` and `allowSensitive`, both required, and are described as validating and creating new user code and returning the code record id and initial version. They brought the tool count from 60 to 63 *(probed 2.5.3.111–2.5.3.124, C-8 Pro, gateway 0.1.6–0.1.7 tool list and schema, no create run)*. There is still no delete tool *(absent 2.5.3.111–2.5.3.124, native MCP gateway 0.1.6–0.1.7 tool list)*.
- `allowSensitive: false` is refused before anything else is checked.
- `version` is shared with the code editor. A stale or replayed version is refused with "Code version changed; read it again before updating". A successful update returns the new version.
- A compile error returns the compiler message and changes nothing. Source that is not a script (`"x"`) returns a bare `java.lang.NullPointerException` and changes nothing. App source sent to a driver id fails on `definition()`.
- An update takes effect at once, and a changed `namespace` in `definition()` is accepted silently, which changes the code's identity.
- The list covers user code only. A code id of the wrong kind returns "Editable user code not found".

### Event resources and request limits

- `resources/subscribe {uri}` arms a per-session cursor at the current time. Each `resources/read` of that event resource then returns only the events since the last read and moves the cursor, with no SSE stream open. Without a subscription, a read of an event feed is stateless and returns a full page *(probed 2.5.3.111, C-8 Pro)*.
- The GET SSE stream only signals: it sends `notifications/resources/updated` with `params: {uri}` and no event data, so a consumer reads the resource after each signal. `Last-Event-Id` does not replay missed signals. `eventBufferSize` is 512, the per-session read backlog, not a replay depth *(probed 2.5.3.111, C-8 Pro)*.
- `list_hub_events` and `list_location_events` take no arguments and return a fixed recent window, 50 events for the hub list *(probed 2.5.3.111, C-8 Pro)*.
- The gateway has no log tool or resource *(absent 2.5.3.111, C-8 Pro, the tool and resource lists)*.
- `allowSensitive` is asserted by the caller: the server checks only that it is present, so a client sets it itself. Seen on a virtual lock *(probed 2.5.2.116, C-8 Pro)*.
- A token in the query string takes precedence over the Bearer header, and a 401 body echoes a query-string token *(probed 2.5.2.134)*.

## Maker API specifics


- Device notes are read-only: `GET /devices/{id}` carries a `notes` key (added in 2.5.0), and nothing writes them. The documented device writers are `setLabel`, `setDriver` and `deleteDevice`. `/devices/{id}/setNotes?notes=…` is treated as a device command and returns 404 *(probed 2.5.2.129)*.

- **Event POSTs (`URL to POST device events to`) send no custom headers.** The settings page has no field for headers, a body secret or a signature. Credentials written into the URL (`http://user:pass@host/…`) are not in the first request, which has no `Authorization` header *(probed 2.5.3.107, C-8 Pro, throwaway instance, plain HTTP over loopback)*.
  - When the server answers it with `401` and `WWW-Authenticate: Basic`, Maker API sends the event again with `Authorization: Basic` built from them. Each event then costs two requests.
  - The password stays out of the request line, so a default access log records at most the user name *(inferred: the common and combined log formats log `%u` and the request line, not the `Authorization` header)*.

- **With `cloudAccess` false, cloud calls are refused for everything except modes and HSM, which answer and accept commands.** Calls go through `cloud.hubitat.com/api/{hubUID}/apps/{id}/…` with the instance's token. A refusal is a 200 with the body `{"result":"not authorized"}`, so read the body *(probed 2.5.3.151–2.5.3.152, C-8 Pro and C-7)*.
  - Modes and HSM: `GET /modes` and `GET /hsm` return the same answer as locally, byte for byte *(probed 2.5.3.151, C-8 Pro, throwaway instances; probed 2.5.3.152, C-7, existing instance)*.
  - `GET /modes/{id}` switched the hub's mode; `GET /hsm/armAway` armed HSM and `GET /hsm/disarm` disarmed it *(probed 2.5.3.151, C-8 Pro, throwaway instances, mode and HSM restored)*.
  - Refused while the same call answers locally: `/devices`, `/devices/all`, `/devices/{id}`, its `/events`, `/commands` and `/devices/deviceData/{id}`, a device command, `/hub/info`, `/rooms` and `/postURL/{url}` (setting left unchanged) *(probed 2.5.3.151, C-8 Pro, throwaway instance and switch)*.
  - Also refused: a picked hub variable, read and set (value unchanged), and `/room/insert`, `/room/update/{id}`, `/room/delete/{id}`, `/room/select/{id}` (nothing changed) *(probed 2.5.3.151, C-8 Pro, throwaway instance, variable and room)*.
  - Locally, `/room/insert` without `deviceIds` answered 500; with `deviceIds` it answered `{"roomId":…}` *(probed 2.5.3.151, C-8 Pro, throwaway instance)*.

- **Modes:** `GET /apps/api/{id}/modes` → `[{"active":true,"id":1,"name":"Day"}, ...]` (`Content-Type: application/json`); `GET /apps/api/{id}/modes/{modeId}` switches to that mode and answers the list as it is afterwards; an unknown id or a non-numeric one changes nothing and still answers 200 with the list *(probed 2.5.2.135)*.

### Status codes

Status codes follow REST for authentication and lookup, while a write the hub declines comes back as 200 *(probed 2.5.2.133)*:

- 401 with an XML `invalid_token` body: missing or wrong `access_token` *(probed 2.5.2.133)*.
- 404 with plain text: an unknown path (JSON `{"error":true,"message":"Not Found"}`); a device that doesn't exist or isn't picked ("Device not found or not authorized"); a command the device doesn't have ("…not authorized to send that command"); a hub variable that doesn't exist or isn't picked ("Hub variable not found or not authorized"). The API doesn't say whether the object is missing or only not picked *(probed 2.5.2.133)*.
- 500 with JSON `{"error":true,"type":…,"message":"An unexpected error occurred."}`: the command threw, for example `on` called with an argument *(probed 2.5.2.133)*.
- 200 with nothing applied: a hub variable value of the wrong type (`{"result":"not authorized"}`), a mode id that doesn't exist (returns the mode list unchanged), an HSM command while HSM access is off (`{"hsm":null}`) *(probed 2.5.2.133)*.

A client must therefore compare the body of a 200 with what it asked for: for a variable write, check that `value` came back *(inferred: the 200 cases above)*.

### Device commands with arguments

- `GET /apps/api/{appId}/devices/{deviceId}/{command}/{args}?access_token={TOKEN}`. Several arguments go comma-joined in one path segment (`/holdProfile/Sleep,next`); separate segments (`/holdProfile/Sleep/next`) answer 404 *(probed 2.5.2.129)*.

### Device events via Maker API

- `GET /apps/api/{appId}/devices/{deviceId}/events?access_token={TOKEN}` *(probed 2.5.2.135)*
- Returns array: `[{"device_id","label","name","value","date","unit","isStateChange","source"},...]` *(probed 2.5.2.135)*
- Most recent events first; useful for verifying app behavior in tests *(probed 2.5.2.135)*

### Maker API additions in 2.4.4

Firmware 2.4.4.146 added room-management endpoints and a device-data endpoint to Maker API, and 2.4.4.151 added set-device-name and set-device-driver endpoints; their paths, methods, query parameters and responses are not recorded here *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*.

Capabilities advertised (per the 2.4.4 release-notes thread):
- Room management (create / list / rename / delete?) *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*
- Per-device "device data" retrieval *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*
- Set device name *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*
- Set device driver *(staff: [gopher.ny](https://community.hubitat.com/t/release-2-4-4-available/161597))*
