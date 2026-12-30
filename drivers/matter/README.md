<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Matter RVC with Service Area

A driver for Matter robot vacuums. It does what the built-in "Generic Matter RVC" driver does and adds room cleaning through the Matter 1.4 Service Area cluster, which the built-in driver doesn't read. Written for a Roborock Qrevo 2 Pro; it uses only standard Matter clusters, so other robots that expose Service Area should work too.

## Install

1. Add `MatterRVC.groovy` under **Drivers Code**.
2. On the robot's device page, set **Type** to "Matter RVC with Service Area" and save.
3. Click **Configure**. It reads every attribute and subscribes to changes; `supportedAreas` should fill with your rooms within a few seconds.

## Commands

| Command | What it does |
|---|---|
| `startCleaning` (also `start`, `on`) | Full clean: clears the room selection, then switches the run mode to Cleaning |
| `cleanAreas(areas)` | Cleans the listed rooms. Comma-separated room names or area IDs; names match ignoring case and accents (`salon, entree`) |
| `pause` / `resume` | Pause and resume the current job |
| `returnToDock` (also `off`) | Sends the robot home (GoHome; Idle run mode if the robot lacks GoHome) |
| `stop` | Switches the run mode to Idle |
| `setCleanMode(mode)` | Picks a clean mode by name, e.g. `Quiet, Vacuum Only`; the names are in the device's state as `cleanModes` |
| `refresh` / `configure` | Re-read attributes / re-read and re-subscribe |

`cleanAreas` first sends the room list, waits for the robot to accept it, then starts cleaning. A name that matches no room, or a selection the robot refuses, logs an error and sets `lastError`; nothing starts.

## Attributes

`operationalState` (docked, charging, running, paused, seeking charger, …), `operationalError`, `runMode`, `cleanMode`, `battery`, `switch` (on while cleaning or mapping), `supportedAreas` (JSON `[{id, name, mapId, mapName}]`), `roomsByMap` (the same rooms as text, per map, with `no rooms published` for a map that has none), `selectedAreas` (names, or `all`), `currentArea`, `progress`, `lastError`.

## Known limitations

- `currentArea` and `progress` stay empty on robots that don't report them. The Qrevo 2 Pro doesn't.
- Room names containing a comma can't be given by name; use the area ID from `supportedAreas`.
- On a robot with several maps, `cleanAreas` looks only among the rooms the robot currently publishes. If a name is there for two maps, it matches the first; use the ID.
- Otherwise prefer names to IDs: some robots renumber their areas.
- The Qrevo 2 Pro publishes the rooms of one map at a time over Matter, and that map isn't always the loaded one: after a floor switch it can keep giving the previous floor's rooms, even to **Refresh**. The robot doesn't report which map is loaded, so the driver can't detect this. Check `roomsByMap` before cleaning by room. To get the loaded floor's rooms, open the room-name editor in the Roborock app and confirm; no name has to change.
- Selecting rooms while a job is running depends on the robot (Service Area's SelectWhileRunning feature); the Qrevo 2 Pro doesn't support it, so pause or dock first.
- Room names, modes and map come from the robot's own app. Rename rooms there, then click **Refresh**.
