<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Hub & Location Event Archive

Keeps the hub's hub and location events past the limits of the hub's own lists, in capped File Manager files, with a page to search them.

## What it does

The app subscribes to every location event and stores each one as it happens. Once an hour, after a restart, and 5 seconds after a save, it also reads the hub's two event lists (`/hub/eventsJson` and `/logs/eventsJson`) over loopback. That read adds what the subscription can't see: events from before the install, events during a restart, and events with no value. An event seen both ways is stored once, by its event id; an event without an id can be stored twice.

Events wait in memory and are written every 5 minutes, or as soon as 100 are waiting. A restart or a code save loses the waiting events; the next read of the lists brings back those the hub still holds.

## Install

1. Add `HubEventArchive.groovy` in **Apps Code**.
2. In **Apps**, choose **Add user app** and pick **Hub & Location Event Archive**, then press **Done**.
3. Open the app and click **Open the event archive**.

The app turns OAuth on for itself and creates an access token: read [Access](#access) before you install it. If it can't turn OAuth on, its page says how to do it by hand, and events are still kept. The page (`hubeventarchive-ui.html`) is downloaded from GitHub into File Manager on first use and again when its version differs from the app's. The app installs once per hub.

## Settings

| Setting | Default | Notes |
|---|---|---|
| Events per file | 2000 | 100 to 10000 |
| Location files | 25 | 1 to 200. The oldest file is deleted when a new one starts beyond this count |
| Hub files | 5 | 1 to 200 |
| Maximum age in days | 0 | 0 for no age limit. A file whose newest event is older is deleted; the newest file is always kept |
| Delete the stored events when this app is removed | off | |
| Events to skip | _(blank)_ | Event names, one per line or separated by commas. End a name with `*` to match its start, as in `variable:hydro_*` |
| Also hide names and addresses | off | Applies to events stored from then on: device, app, room and hub names become aliases, and IP and MAC addresses, emails, phone numbers, coordinates and serial numbers are masked |
| Allow opening the archive through the Hubitat cloud | off | Under **Access from away**. See [Access](#access) |
| Enable info logging / debug logging | on / off | |

### Why several files

An app can't add a line to a File Manager file: it has to download the whole file and upload it again. Each save, every 5 minutes or after 100 waiting events, rewrites only the newest file of a list, so its size sets what a save costs. A full file is never written again.

- **Saves stay cheap.** A file of 2,000 events is about 200 to 250 KB, and a save that rewrote one took about 14 ms on a C-8 Pro. The default store kept in one file would be about 7 MB, and adding a line to an 8 MB file took 200 to 390 ms on a C-8 Pro or a C-7, at every save.
- **Old events go a file at a time.** When a list reaches its number of files, starting a new one deletes the oldest. History shrinks in steps of one file, not one event at a time, which would mean rewriting a large file at every save.
- **A damaged file costs only its own events.** Only the newest file is ever rewritten.

More events per file means fewer files, slower saves, and larger steps when the oldest file is deleted. Fewer events per file means quicker saves and more files. The defaults keep each file small and the total near 60,000 events.

Passwords, tokens and keys are always masked before an event is stored. A secret in a plain value under a harmless name can't be recognized: add that event to **Events to skip**.

The app's page shows how many events each list holds, how far back they go, when the hub's lists were last read, and how many events the settings keep. It also says since when the app has been recording every event. With **Events to skip** set, it also counts the events left out, in all and per name under **Events to skip**; a name removed from the list loses its count.

A second table, headed with a link to File Manager, shows how many files each list has against its limit and their size, and every File Manager file on the hub with the space left. It warns when:

- a file the app lists is missing from File Manager, as after deleting one there by hand. **Forget the missing files** removes them from the app's list. Delete stored files through the settings (fewer files, or a maximum age) rather than in File Manager when you can.
- File Manager holds event files of another install of this app, left by one removed without deleting its events.
- File Manager has less than 50 MB free. It holds about 1 GB on every hub model.

**Read the hub's lists now** and **Save waiting events now** are under **Maintenance and logging**.

## The page

The page shows the events stored up to the moment it opened; reload it for newer ones. It follows the hub's light or dark theme. The screenshots here use made-up events.

![Every stored event: bars over time, the shaded part before recording began, marks for critical events and warnings](images/overview.png)

| Element | What it shows |
|---|---|
| Title line | The hub's name, how many events are shown, and how far back they go |
| Bars | How many events fall in each slice of time, under the current filters. Bar height grows with the square root of the count, so a burst doesn't flatten the rest; hover a bar for its exact count. Click a bar to show its whole day, or drag across the bars to zoom in on a period; the bars then cover only that range |
| Dashed line, shaded part | When the app started recording. Before it, the store holds only what the hub's lists still kept at the first read: the last few events of each name (the hub's maximum event count, 11 on the hubs tested). Daily events such as sunrise reach back that many days, rare ones further, so days there can be sparse or empty |
| Red circle under a bar | That slice holds a critical event |
| Amber square under a bar | That slice holds a warning, and no critical event |
| Search box | Words match names, values and descriptions, in any case, and every word must match. `-word` leaves events out, `"two words"` matches a phrase, **Regex** treats the search as a regular expression |
| **Hub and location**, **All types** | Spreadsheet-style filters on the event's source and type. Uncheck an item to leave it out; uncheck **All**, then check one, to see only that one |
| ◀ ▶, **Zoom out** (under the bars) | With one day shown, move to the previous or next day. **Zoom out** goes back to the range shown before the last zoom |
| Dates | Show events from and to these days |
| **Clear filters**, **Export CSV** | Reset every filter; save the events shown as a CSV file |
| **Event names** (side) | Every name with its count; check names to see only those. On a narrow screen the **Names and rules** button shows it |
| Highlight rules (side) | Text and a colour; matching events are highlighted. Kept in this browser only |
| Event list | One row per event, newest first, grouped by day: time, source, label, name, value, description. Click a row for all its fields and the events just before and after it |
| **Help** | A short guide to the page |

Labels and colours in the list, and the marks under the bars:

| Label | Events |
|---|---|
| ● Critical (red) | `lowMemory`, `severeLoad`, `zwaveCrashed`, `schedulerFailed`, `zigbeeOff`, and `zigbeeStatus` or `zwaveStatus` with the value `offline` |
| ▲ Warning (amber) | `manualReboot`, `manualShutdown`, `spammyDevices` |
| ■ Notice (blue) | `systemStart`, `update`. Normal events, so they get no mark under the bars |

Keys: `/` goes to the search box, `j` and `k` move to the next and previous event, `[` and `]` show the previous and next day, `Esc` closes a menu or the details. The address holds the filters, so a bookmark brings a view back.

Click a bar to show its whole day; ◀ ▶ step from day to day:

![One day, with the previous and next day buttons](images/day.png)

Drag across the bars to zoom in further. Here, two hours of a night when the hub's load went severe, the Zigbee radio went off and the hub was rebooted:

![A two-hour zoom with critical, warning and notice events labelled](images/zoom.png)

Click a row for all its fields and the events just before and after it:

![The details of one event](images/details.png)

## Files

| File | What it is |
|---|---|
| `HubEventArchive.groovy` | The app |
| `hubeventarchive-ui.html` | The page, served by the app from File Manager |

In File Manager the events are in files named `hubeventarchive-<token>-hub-<n>.jsonl` and `hubeventarchive-<token>-location-<n>.jsonl`, one event per line.

## Backups

The hub's local backups hold its database, not File Manager files, so they don't include the stored events. A cloud backup (Hub Protect or Cloud Backup subscription) includes File Manager files up to 100 MB in total ([Hubitat docs](https://docs2.hubitat.com/user-interface/settings/backup-and-restore)). Otherwise, download the `hubeventarchive-…jsonl` files from File Manager, or use **Export CSV** on the page. Restoring a database backup brings back the app's settings and its list of files; a file missing from File Manager then reads as empty.

## Access

> **OAuth and the access token.** On install, the app turns OAuth on in its own **Apps Code** entry, as you would by hand with **OAuth → Enable**, and creates an access token for itself. That token is the only key to the stored events: hub security does not apply to it. Anyone on your network who has it can read them, through the **Open the event archive** link. Treat the link as a password: don't post it or a screenshot of the address bar. If it leaks, **Reset access token** on the app's page gives a new token after a confirmation; the old links and open tabs stop working, and the stored events are kept.

The link works on the hub's network. Hubitat's cloud (`cloud.hubitat.com`) relays requests to every app's endpoints, so the app refuses every request that comes that way unless **Allow opening the archive through the Hubitat cloud** is on. Turned on, the app's page shows a second link, **Open it through the Hubitat cloud**, which works from anywhere and also carries the token: anyone who has that link can read the stored events. Through the cloud the app's responses are compressed, since the relay carries at most about 128 KB each; a file of the default 2,000 events travels as about 30 KB. Files of more than about 5,000 events may not fit.

Share either link only as you would a Maker API link. The random token in the file names keeps them from being guessed: File Manager serves a file by its name without a login, even with hub security on. Removing the app removes its endpoints; the files stay unless **Delete the stored events when this app is removed** is on.

## Endpoints (OAuth)

| Endpoint | Returns |
|---|---|
| `GET /ui` | The page |
| `GET /api/index` | The stored files of each list, with their event counts and time range, and the app's status |
| `GET /api/file/:stream/:n` | One stored file, as text |
| `GET /api/tail` | The events waiting to be written |

## More

- [Apps](../README.md)
