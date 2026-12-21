<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Platform Switcher

Installs the latest public release, the latest beta or any platform build stored on the hub, from one app page

A hub enrolled in the beta program sees only beta builds on its Check for Updates page. Getting it onto the latest public release takes the Diagnostic Tool: copy the hub's MAC, open port 8081, log in, Download Latest Version, then Restore Previous Version. This app does the same from the app page, on the hub it runs on.

## What it does

1. **Install the latest public release.** Downloads it if the hub does not have it yet, then asks before switching to it. The switch goes to an older or a newer build than the running one.
2. **Install the latest beta.** Shown when the hub offers a beta update. It uses the Check for Updates page's own request, for this hub only.
3. **Switch to a stored build.** Lists the builds kept on the hub, marked Running, Older or Newer, Latest public, and Rollback (the build the hub keeps protected).
4. **Download an older version line.** Stores the latest build of a line from the back catalogue, such as 2.4.4, so you can switch to it. The line still receiving releases and the stable line before it come through action 1.

Every switch or update restarts the hub, so it goes through a confirmation with the from and to builds. The page reports the result once the hub is back. If the hub does not come back, the Diagnostic Tool at `http://<hub address>:8081` can restore a build.

It does not update other hubs, schedule anything, or delete stored builds (the Check for Updates page does that).

## Requirements

- If Settings, Network limits hub access to listed addresses, the list must include the hub's own address. The Diagnostic Tool applies the list to requests from the hub itself after a restart, and the app reaches it at the hub's own address. The app says so when the tool refuses it.
- A download needs disk space; while the hub reports low space, the app offers none.

## Notes

- One download runs at a time: the app refuses a new action while one is running, including a download started from the Diagnostic Tool page.
- While a download runs, do not open Settings, Check for Updates: its storage check ends a Diagnostic Tool download ("Update failed, please try again"). The app's own page avoids that check while a download runs.

## Install

Apps Code, New App, Import: `https://raw.githubusercontent.com/iamtrep/hubitat/refs/heads/main/apps/PlatformSwitcher/PlatformSwitcher.groovy`. Then Apps, Add User App, Platform Switcher. One instance per hub.

## Tests

`groovy apps/PlatformSwitcher/tests/test-switcher-core.groovy` checks the version order, the version lines and the back catalogue offered for download, off the hub.
