<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Hub Socket Stream

Prints a Hubitat hub's live event, log, Zigbee or Z-Wave stream to stdout, one JSON record per line. Python 3, standard library only.

```
python3 hub-socket-stream.py <hub-address> [eventsocket|logsocket|zigbeeLogsocket|zwaveLogsocket]
```

The socket defaults to `eventsocket`. Redirect the output to a file to keep a log.

## Hub security

From firmware 2.5.3, a hub with hub security on closes `/eventsocket` and `/logsocket` unless the connection carries a login session. Set the hub login in the environment and the script logs in first:

```
export HUBITAT_USERNAME='admin'
export HUBITAT_PASSWORD='…'
python3 hub-socket-stream.py 192.168.1.10 logsocket
```

Without hub security, leave them unset. `/zigbeeLogsocket` and `/zwaveLogsocket` need no login either way.

## Behaviour

- It logs in with a form `POST /login` and sends the `HUBSESSION` cookie on the websocket request. A wrong password stops the script with "login refused".
- When the connection drops, it logs in again and reconnects, waiting 5 s and doubling up to 5 minutes after repeated failures. A hub session ends after 24 hours without activity, so each reconnect gets a new one.
- Records are printed as the hub sends them. Event records carry no timestamp; log records do.

These sockets are not a documented Hubitat interface and may change with any firmware.
