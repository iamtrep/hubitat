<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Cross-app TODO

Work that spans several apps. Per-project backlogs live next to their code: [`apps/MultiHubInventory/TODO.md`](apps/MultiHubInventory/TODO.md), [`drivers/thirdreality/TODO.md`](drivers/thirdreality/TODO.md), [`drivers/thirdreality/TODO-3RDP01072Z.md`](drivers/thirdreality/TODO-3RDP01072Z.md) and `integrations/FGLair/TODO.md`.

## App page UI patterns

Adopt the `dynamicPage` rendering options documented in [App page rendering](docs/hubitat-platform-apps.md#app-page-rendering-dynamicpage). Ordered by value.

### 1. Confirm destructive buttons

This button acts on a single click straight from `appButtonHandler`:

- `integrations/visiblair/VisiblAirManager.groovy`: "Remove orphaned devices"

Replace it with an `href` to a confirmation page that lists what will be removed, hides Done, and carries a single-use token in the confirm `href` `params`. `window.alertHubitat` does not fit here; it has no confirm result. `integrations/FGLair/FGLairManager.groovy` (confirmation pages section) and `integrations/Blink/BlinkManager.groovy` implement this.

### 2. SwitchMonitor group delete

`removeGroupPage` has a confirm button and a Cancel link, but its `nextPage` button is a third exit that does nothing. Hide it, or drop `nextPage`.

### 3. Status colors (opportunistic)

Inline `color:red/orange/green` appears in HubInspector, WellMonitor, SensorAggregatorDiscreteChild and the integration managers. Switch to PrimeFlex color classes only when already editing those pages.

### Out of scope

- HubInspector and MultiHubInventory keep their real UI in the SPA; their native pages are thin.
- HubInspector paragraphs that rely on `\n` line breaks (the OAuth instructions and version block) must not get `rawHtml`.

## Maker API endpoints added in 2.4.4

Firmware 2.4.4.146 and 2.4.4.151 added room-management, device-data, set-device-name and set-device-driver endpoints to Maker API ([Maker API additions in 2.4.4](docs/hubitat-internal-apis-apps.md#maker-api-additions-in-244)). Their paths, methods, query parameters and responses are not recorded. Capture the requests a Maker API instance's page makes (browser DevTools, Network tab, saved as a HAR) and document them with their evidence marks before writing code against them.
