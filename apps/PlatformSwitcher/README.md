<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Platform Version Switcher

Installs the latest public release, the latest beta or any platform build stored on the hub, from one app page

A hub enrolled in the beta program sees only beta builds on its Check for Updates page. Getting it onto the latest public release takes the Diagnostic Tool: copy the hub's MAC, open port 8081, log in, Download Latest Version, then Restore Previous Version. This app does the same from the app page, on the hub it runs on.

## What it does

1. **Install the latest public release.** Asks first, then downloads it if the hub does not have it and switches to it; one answer covers both. The switch goes to an older or a newer build than the running one. Download without switching stores it and shows which build it is. On the latest public release the section only offers Check again.
2. **Install the latest beta.** Shown when the hub offers a beta update. It uses the Check for Updates page's own request, for this hub only.
3. **Switch to a stored build.** Lists the builds kept on the hub, marked Running, Older or Newer, Latest public, and Protected (rollback), the build the hub keeps and will not delete. The hub does not say which builds are betas, so the app marks only what it can establish: Beta for a build newer than the latest public release, Public for the Diagnostic Tool's stable release and for builds it downloaded through an older line. Any other build has no mark; hover its number for why.
4. **Download an older version line.** Stores the latest build of a line from the back catalogue, such as 2.4.4, so you can switch to it. The back catalogue is every line older than the Diagnostic Tool's latest stable release; that line and newer ones are not served this way.
5. **Build history.** A page listing the builds the hub has run, newest first: from when, to when, how long, and whether a hub update or a switch or restore started it. It reads the hub's own events each time it opens, so it goes back only as far as the hub keeps them, and before the oldest startup event only the hub's own updates show.

Every switch or update restarts the hub, so it goes through a confirmation with the from and to builds, which expires after 10 minutes. While it runs, the page shows only its progress and a button to stop: Cancel before the request goes out, Stop waiting after, with a line on what that can and cannot undo. A beta download can be cancelled on Settings, Check for Updates. During the restart the page shows a restart notice (for a beta update, the hub's own restart page) and comes back by itself; it reports the result once the hub is back. If the hub does not come back, the Diagnostic Tool at `http://<hub address>:8081` can restore a build.

A switch to an older version line, such as 2.5.3 to 2.4.4, also asks you to tick that you have a backup: apps and drivers that need a newer platform may stop working there. Below 2.5.3.130 this app cannot list stored builds, so the way back from there is the Diagnostic Tool.

Switching to the latest public release keeps the hub in the beta program; the hub goes on offering beta updates.

It does not update other hubs or schedule anything, and it never deletes a stored build itself. The hub's own beta update may remove an older stored build that is not protected.

## Requirements

- Platform 2.5.3.130 or later: the list of stored builds comes from a request older builds do not have.
- If Settings, Network limits hub access to listed addresses, the list must include the hub's own address. The Diagnostic Tool applies the list to requests from the hub itself after a restart, and the app reaches it at the hub's own address. The app says so when the tool refuses it.
- A download needs disk space; while the hub reports low space, the app offers none.

## Notes

- One download runs at a time: the app refuses a new action while one is running, including a download started from the Diagnostic Tool page.
- While a download runs, do not open Settings, Check for Updates: its storage check ends a Diagnostic Tool download ("Update failed, please try again"). The app's own page avoids that check while a download runs.

## Install

1. Add `PlatformSwitcher.groovy` in **Apps Code**.
2. In **Apps**, choose **Add user app** and pick **Platform Version Switcher**. One instance per hub.
