<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Log Monitor

> [!WARNING]
> Log Monitor handles every line each connected hub logs, so it adds load to the hub it runs on, and a hub that logs a lot can slow down noticeably. Install it at your own risk, and remove it if the hub becomes sluggish. It is not a Hubitat product: report problems on [GitHub](https://github.com/iamtrep/hubitat/issues), not to Hubitat support.

A Hubitat Elevation app that reads the live log stream (`/logsocket`) of one or more hubs and sends the lines that match its filters to notification devices, a File Manager file or a webhook. Passwords, tokens and keys in those lines are masked before they leave the app; device, app and hub names can be replaced with aliases too.

The parent app (`Log Monitor`) does the filtering, deduplication, rate limiting, masking and output. Each connection to a hub is a child `Log Monitor Bridge` device, which only receives log lines and passes them on.

## Features

### Bridges (log sources)
- Up to **5 bridges**, each connected to one hub's `/logsocket`
- The local hub is reached on `127.0.0.1:8080`; a remote hub on `ws://{ip}/logsocket`, port 80
- Reconnects after a drop, waiting 5 s and doubling up to 5 minutes between attempts; the wait starts over once a connection has stayed up for 30 s. Configurable ping interval; a manual disconnect stays disconnected
- Reconnects after 30 minutes without a log line (configurable), since a socket can stay open and deliver nothing
- With auto-reconnect on, a bridge that stays disconnected with no connect started for 10 minutes (a hub login answer lost to a code update, say) reconnects; a rejected login keeps its hourly retry
- Logs in to a hub that has hub security, with a username and password stored encrypted on the bridge device. Before each connect it asks the hub whether hub security is on; a hub without it is read with no login, so a username left from before (a reset, a restore, security turned off) does no harm, and a hub whose security comes back is logged into again
- A rejected login (a wrong password, or the account changed on that hub) is retried every hour instead of every 5 minutes, so a fix on either hub is picked up. The bridge logs a warning when it starts and once a day while it lasts, the main page shows "login rejected since", and the app can send a notification (*Notify when a bridge's hub login is rejected*) when it starts, once a day, and when the login works again
- Deleting a bridge leaves the filters that read only from it matching nothing; the delete page and the main page name them, and the filter's page keeps the deleted bridge as a choice until another source is picked. A new bridge never reuses a deleted bridge's device network ID
- Waits 60 s before connecting when the hub has been up for less than 60 s, so it doesn't connect before the hub's websocket service is ready
- Decodes HTML entities in log text and names, including the double encoding remote hubs often send
- The main page shows each bridge's connection status, how many log lines it has received and dropped, and its gaps: how often and how long it had no stream since the hub or the code started. Lines a hub logs during a gap are not replayed
- Loop guards: a bridge ignores its own device's logs, the app ignores its own logs, and a log line from a notification device never triggers a notification (it still reaches file and webhook outputs, masked). A bridge counts as local when its address is blank, `127.0.0.1`, `localhost` or the hub's own IP. On a remote hub, the bridge reads which Log Monitor instances run there and which devices they notify through (when the socket opens and daily); the lines of those Log Monitor instances go to no output here, and the lines of those devices trigger no notification, so two hubs that read each other's logs don't pass lines back and forth

### Filters
- Up to **10 filters**, each configured separately
- Source bridge: one bridge, or all of them
- Log types: any combination of device (`dev`), app (`app`) and system (`sys`) logs
- Levels: any of `trace`, `debug`, `info`, `warn`, `error` (default `error`)
- Device IDs and app IDs: comma-separated lists. When either list is set, a line matches only if it comes from a listed device or a listed app; lines of other types, system logs included, are dropped
- Exclude device IDs and exclude app IDs: comma-separated lists. A line from a listed device or app never matches, even when an include list names it too. System logs are unaffected
- Exclude device and app names: a regular expression searched for in the name the line was logged under (the device or app label). A line from a matching device or app never matches, whatever its message says; an exception's message usually doesn't contain the name. System logs are unaffected. It is checked when saved, and timed, like the patterns below
- Include and exclude patterns: regular expressions searched for anywhere in the log message. A pattern that is not a valid regular expression is not saved, and neither is a new pattern that takes over 500 ms on a 250-character test line (repeated `.*` that can cover the same text is the usual cause). An edited filter keeps its previous pattern; a new filter is not saved, since an empty pattern would match every line. Either way the main page shows the error. Matching runs on the bridge's thread, so a filter whose patterns take 100 ms or more on a line is from then on given at most 250 ms a line; a line that takes longer is skipped, and the main page shows the filter's time and the lines skipped until the filter is saved again
- Dedupe window (0–300 s): holds back a line identical to one already sent (same bridge, type, level, name and message) within the window
- Rate limit (0–60 per minute, 0 for no limit): caps how many lines a filter sends each minute
- A line held back by dedupe or the rate limit goes to no file or POST. For a filter that notifies with incidents it still counts: it adds to its incident's count, or opens a new incident and notifies, so a storm of one line can't hide a different one. The main page shows how many lines each filter held back
- Each filter counts the lines it matched (shown on its edit page). The main page's **Line accounting** section follows every line from the moment a bridge receives it to where it ended: not watched, dropped, matched by no filter, held back, sent, held for a summary, written, cut by the size limit, failed. Each total is shown with what it splits into; a line still on its way (queued, being sent, a POST not yet answered) shows as on its way, and with no lines arriving and nothing queued that is 0, so any other number is a lost line. The app saves its counts with its other saved data, at least once a minute while they change, and each bridge every minute, so a reboot or code update loses at most the last minute's counts. **Reset counts** starts them all again

### Outputs
Each filter can send to any combination of:
- **Notification devices**: any `capability.notification` device, such as Pushover or the Hubitat mobile app. A line that keeps coming back is sent once, as one incident:
  - Repeats are counted, not sent. A repeat that arrives after the reminder delay (default 60 minutes) sends a reminder with the count, and the delay doubles after each reminder, up to 24 hours.
  - Once the repeats stop (default 30 minutes without one, or three times the usual gap between repeats if that is longer), a last notice gives the count and the time span. A line seen only once gets no last notice; it is remembered for a day, so a repeat within that time joins it.
  - Lines count as the same when they come from the same bridge, log type, device or app ID and level, and their messages match once numbers, hex values, UUIDs and Groovy's argument values are set aside. An exception's line number still counts.
  - The main page lists the incidents that are repeating. It cannot show a notification that failed: an error inside a notification device's driver stays in that driver, and Pushover, for one, logs its errors and returns, so a failed send shows only in that device's own log. Those lines never trigger a notification here; a filter can still write them to a file or POST them.
  - An error that repeated every 2 minutes for 5½ hours sends 4 notifications this way.
- **Notification limit**: at most 20 notifications an hour across all filters (configurable; 0 turns it off). Past it, notifications are held and each filter sends one summary of them every 15 minutes, with identical ones counted, cut to 1,000 characters. The hour's count and the held notifications are saved once a minute, so a reboot or code update keeps them.
- **File**: appended to a File Manager file as CSV, kept under a size limit (512 KB by default) by dropping the oldest rows. A file the app cannot read is left as it is, and the rows lost are counted on the main page. File Manager has no append, so two writers of one file lose rows (the last upload wins); when a file no longer ends with what the app last wrote, the main page says something else writes it too
- **HTTP POST**: a JSON body sent to a URL, 5-second timeout. After a failure the app pauses POSTs to that URL, doubling the pause up to 60 minutes, or longer if the server sends `Retry-After`. A 401, 403, 404 or 410 stops POSTs to the URL until a filter that uses it is saved again

The app also logs each line it sends, at info level.

### Privacy

**Secrets are always masked**, in every output, in the app's own log lines and in its error messages. There is no setting to turn this off. A masked token or key keeps its last 4 characters, so it can still be matched against the issuing side (Maker API's token, an app's endpoint URL); a password, PIN or Basic credential is replaced entirely.

| Found in a log line | Shown as |
|---|---|
| A URL's query or fragment parameter named like a credential (`access_token`, `apiKey`, `X-Amz-Signature`, ...) | `access_token=••••••••a7b8` |
| The password in `user:password@` | `admin:••••••••@host` |
| A URL path segment that looks generated (16+ letters and digits), where Slack, IFTTT and Home Assistant webhooks keep their key | `/services/T0001/B0002/••••••••Z3nB` |
| `Authorization: Bearer …`, `Bearer …` | `Bearer ••••••••Z3nB` |
| `Authorization: Basic …`, `Digest …`, `Negotiate …` | `Basic ••••••••` |
| A value next to a secret-looking key, in JSON, Groovy maps or `key=value` text (`"apiKey": "…"`, `password:…`, `refresh_token=…`) | `"apiKey": "••••••••Z3nB"`, `password:••••••••` |
| A JSON Web Token | `••••••••NDU2` |
| A bare UUID (Hubitat's access tokens are UUIDs) | `••••••••a7b8` |
| The body of a PEM private key | `-----BEGIN PRIVATE KEY----- •••••••• -----END PRIVATE KEY-----` |

A value written after a secret-looking key without `:` or `=` (`API key '…'`, `password "…"`) is masked the same way. A key that only describes a secret (`tokenExpiry`, `authUrl`, `passwordSet: true`) is left as is.

**Private details are hidden per filter**, with *Hide private details* (off by default), in every output and in the app's own log line about each line it sends:

| Found in a log line | Shown as |
|---|---|
| Device, app, room and hub names, and bridge names | a stable alias such as `amber-otter` |
| Private IPv4 address | first and last octet: `192.•.•.40` |
| Public IPv4 address | first octet: `161.•.•.•` |
| IPv6 address | first group (unique local: first and last) |
| MAC address, Zigbee EUI-64 | vendor prefix and last byte: `34:E1:D1:••:••:18` |
| Email address | `a•••@example.com` |
| Phone number | last 2 digits |
| Coordinates | rounded to 1 decimal (about 10 km) |
| Serial number | last 4 characters (2 when shorter than 12) |
| Wi-Fi SSID, Z-Wave home ID | `••••••••` |
| `.local` host name | `••••.local` |

An alias stays the same for a given name on a given install, and it is mixed with a random value created on install, so a guessed name can't be checked against it. Names come from the log lines themselves and, for the local hub, from its device and app lists, read each time the app is saved with **Done** and daily at about 4 AM. The daily read also drops the names that are no longer on the local hub and that no log line has shown for 30 days, such as a renamed device's old name. The app keeps at most 2,000 names; a name that finds the list full is still never sent as it is, but as a placeholder such as `name-3fa9c21b`, in the name and in the message. A name is replaced only where it stands as a whole word, longest name first. Names shorter than 3 characters, mode names, app labels left at their app's name, device names left at their driver's name, and generic names (`Home`, `Hubitat`, `Hub`, `Local Hub`) are not replaced. Loopback, link-local and documentation addresses and firmware versions such as `2.5.2.129` are left as they are. Device and app IDs and log timestamps are kept.

Filters match on the original line: include and exclude patterns, ID lists, the dedupe window and incidents see the line before masking. The text an incident keeps for its last notice is the masked one.

## Requirements

- **Hubitat platform 2.5.0 or newer**: the app uses the `menu: "Apps"` definition field added in 2.5.0
- No devices are needed: the install creates one bridge to the local hub

## Installation

### 1. Install the bridge driver

In **Drivers Code** → **New Driver** → **Import**:

```
https://raw.githubusercontent.com/iamtrep/hubitat/main/apps/LogMonitor/LogMonitorBridge.groovy
```

Click **Save**.

### 2. Install the app

In **Apps Code** → **New App** → **Import**:

```
https://raw.githubusercontent.com/iamtrep/hubitat/main/apps/LogMonitor/LogMonitor.groovy
```

Click **Save**.

### 3. Create the app instance

**Apps** → **Add User App** → **Log Monitor**. The first install creates a child device called **Local Hub**, which connects to `127.0.0.1:8080/logsocket`.

### 4. (Optional) Add bridges to other hubs

On the main page, **Add Bridge** asks for a name and an IP address. Each hub gets its own child device and connection status.

### 5. Add filters

**Add New Filter** on the main page. **Next** at the bottom of the filter page saves the filter and returns to the main page. Each filter has its own **Delete** link on the main page.

## Configuration

### Bridge

Set on the app's bridge page:

| Setting | Default | Description |
|---|---|---|
| Bridge name | _(required)_ | Shown in output lines |
| Hub IP address | _(blank)_ | Blank for the local hub. For another hub, its IP address, without `http://` or a port; the bridge connects on port 80 |

Set on the app's main page, under Bridges:

| Setting | Default | Description |
|---|---|---|
| Notify when a bridge's hub login is rejected | _(none)_ | Notification devices told when a bridge's hub turns its login down, once a day while it lasts, and when it works again. Separate from the filters' notifications and their hourly budget |

Set on the bridge device's page:

| Setting | Default | Description |
|---|---|---|
| Hub username | _(blank)_ | Only for a hub with hub security. Clearing it also removes the stored password |
| Hub password | _(blank)_ | Stored encrypted and never shown again; enter it only to change it |
| Store the hub password encrypted | on | An encrypted password can be read only on this hub. When moving to another hub, leave this on and enter it again there: a backup made with it off holds the password in plain text. To carry it over instead, turn it off and save, back up, restore on the new hub, then turn it back on. Off, the password stays in its field |
| Auto-reconnect on disconnect | on | Reconnect after a drop, with the waits above |
| Reconnect after minutes without a log line | 30 | 0 turns it off. A quiet hub may reconnect once per period, which is harmless |
| WebSocket ping interval | 30 s | Keepalive ping, 10–300 s |
| Enable info logging | on | Connect and disconnect messages |
| Enable debug logging | off | Connection details; turns itself off after 30 minutes |
| Enable trace logging | off | One line per log line received (very verbose); turns itself off after 30 minutes |

The bridge device has **Connect**, **Disconnect** and **Reconnect** commands. Its `connectionStatus` attribute is `initializing`, `connecting`, `connected`, `reconnecting`, `disconnected`, `login failed` or `error`. `login failed` means the hub rejected the username or password (retried every hour), or did not answer the login (retried with the waits above).

### Filter

| Setting | Default | Description |
|---|---|---|
| Filter name | _(required)_ | Shown in notifications, log lines and the POST body |
| Source bridge | All bridges | Shown when there is more than one bridge |
| Device / App / System logs | all on | Which log types to watch |
| Levels to monitor | `error` | Any of `trace`, `debug`, `info`, `warn`, `error` |
| Device IDs | _(blank)_ | Comma-separated device IDs |
| App IDs | _(blank)_ | Comma-separated app IDs |
| Exclude device IDs | _(blank)_ | Comma-separated device IDs whose lines never match |
| Exclude app IDs | _(blank)_ | Comma-separated app IDs whose lines never match |
| Include pattern | _(blank)_ | Regular expression; only matching lines are sent |
| Exclude pattern | _(blank)_ | Regular expression; matching lines are dropped |
| Exclude device and app names | _(blank)_ | Regular expression; lines from a device or app whose name matches are dropped |
| Dedupe window | 5 s | 0 turns deduplication off |
| Max events per minute | 30 | Per filter; 0 means no limit |
| Send to notification device(s) | off | Pick one or more notification devices |
| First reminder after | 60 min | For a repeating line; doubles after each reminder, up to 24 h. 0 sends every repeat |
| Incident ends after | 30 min | Without a repeat; then the last notice is sent |
| Append to hub log file | off | A File Manager file name, such as `logmonitor.csv` |
| POST to URL | off | The webhook URL. It is stored encrypted (see Store the POST URLs encrypted) and shown masked; leave the field empty to keep the stored URL |
| Hide private details | off | Aliases and masks as described under [Privacy](#privacy) |

### Notifications

| Setting | Default | Description |
|---|---|---|
| Most notifications per hour | 20 | All filters together; 0 means no limit. Past it, a summary per filter every 15 minutes |

### Log files

| Setting | Default | Description |
|---|---|---|
| Largest log file | 512 KB | 16 to 4096 KB. Past it, the oldest rows go |

### App logging

| Setting | Default | Description |
|---|---|---|
| Store the POST URLs encrypted | on | Encrypted URLs can be read only on this hub. When moving to another hub, leave this on and enter them again there: a backup made with it off holds the URLs in plain text. To carry them over instead, turn it off and save, back up, restore on the new hub, then turn it back on. Off, the URLs are kept in plain text in the app's state |
| Enable info logging | on | One line per line sent |
| Enable debug logging | off | Rate-limit and output errors; turns itself off after 30 minutes |
| Enable trace logging | off | Shown when debug logging is on; turns itself off after 30 minutes |

## Output formats

### Notifications and the app's own log lines

```
<filter>: [<bridge>/<type>/<level>] <name>: <msg>
```

A reminder, the last notice and a summary of held notifications:

```
<filter>: still happening, <count>× since <HH:mm>: [<bridge>/<type>/<level>] <name>: <msg>
<filter>: stopped after <count>× from <HH:mm> to <HH:mm>: [<bridge>/<type>/<level>] <name>: <msg>
<filter>: <n> notifications held back (over <limit> an hour): <count>× <line> | <line> | …
```

### File

One CSV line per line sent:

```
timestamp,bridge,type,level,"name","msg"
```

`timestamp` is `yyyy-MM-dd HH:mm:ss` in the hub's time zone. Line breaks in a name or message are written as spaces, so each row is one line. File Manager has no append: the app reads and rewrites the whole file on each batch of rows, and drops the oldest rows past *Largest log file*. A rewrite takes about 14 ms at 512 KB and 30 ms at 1 MB on a C-8 Pro, so a larger limit costs more on every batch.

### HTTP POST body

```json
{
  "filter":  "<filter name>",
  "bridge":  "<bridge name>",
  "type":    "dev | app | sys",
  "level":   "trace | debug | info | warn | error",
  "name":    "<device or app name>",
  "msg":     "<log message>",
  "id":      <device or app id, or null>,
  "time":    "<timestamp from the hub>"
}
```

`name`, `msg` and `bridge` are masked as described under [Privacy](#privacy).

## Performance

Each bridge reads every log line of its hub and keeps only those whose type and level some filter watches; the rest are discarded on arrival. The kept lines wait in a queue of at most 2000, and once a second the bridge passes up to 200 of them to the app, which checks each against every filter. A line that arrives while the queue is full is dropped and counted; if the queue stays full for 30 s, the bridge logs a warning with the count and reconnects. Lines from different bridges are checked at the same time; the outputs of matching lines (notifications, file rows, POSTs) run one line at a time, and rows for the same file are written together, so a burst of matches costs one file rewrite instead of one per row. The outputs run on whichever thread handed in a line, for at most about a second at a time; past that, a scheduled job takes the rest, so the app never holds one of the hub's shared threads for long. All of the app's and the bridge's HTTP calls, the hub login included, are asynchronous, so a remote hub that does not answer holds no thread either. A message longer than 4096 characters is cut to 4096, ending with a note of how many characters were cut (` [cut: N characters]`); every output gets the cut line, and the main page counts them. Each notification, the first one included, is cut to 1,000 characters to fit Pushover, and the rows waiting for one file are never more than its size setting. At most 2000 matched lines wait for their outputs; a line that matches while 2000 are waiting is dropped and counted, and the app logs a warning with the count at most once an hour. The app's own scheduled work (incident endings, summaries, POST results) never waits behind matched lines. Watching `debug` or `trace` levels, or a remote hub that logs heavily, adds the most load. Masking runs only on lines a filter sends, after the rate limit; a held-back line is masked only when it sends a notice or becomes its incident's text. With *Hide private details*, the app keeps the names it knows (up to 2000) in its state, saved at most once a minute.

## File Structure

```
LogMonitor/
  ARCHITECTURE.md           # Where each piece of work runs, what owns which data, rules for changes
  LogMonitor.groovy         # Parent app
  LogMonitorBridge.groovy   # Child bridge driver (websocket connection)
  tests/test-masking.groovy # Offline tests for the masking
  tests/test-filters.groovy # Offline tests for pattern matching and the loop-guard decisions
  tests/test-bridge-queue.groovy # Offline tests for the bridge's queue helpers and the remote hub's Log Monitor instances
  tests/test-aliases.groovy # Offline tests for the name alias list, its cap and its daily cleanup
  tests/test-drain.groovy   # Offline tests for the one-at-a-time drain, its queues, dedupe and the rate limit
  tests/test-saves.groovy   # Offline tests for what the drain saves and the peer list changes
  tests/test-accounting.groovy # Offline tests for the line accounting's balances
```

## License

MIT License. See source file headers for the full text.
