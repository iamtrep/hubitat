<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Driver Test Fixtures & Diagnostic Utilities

Virtual drivers, sandbox introspection tools, and companion test apps that exercise the production drivers and apps in this repo. None of these are intended for everyday device use — they're installed temporarily to back a test or surface platform behaviour.

## Virtual devices

- `VirtualFlowMeter.groovy` — virtual `liquidFlowRate` device used by Well Monitor's behaviour tests
- `VirtualWellPumpSwitch.groovy` — virtual switch + `powerMeter` device for the same suite
- `VirtualMmwavePirSensor.groovy` — virtual device that exposes both PIR and mmWave motion attributes for Motion Fusion testing
- `StubbornThermostat.groovy` — virtual thermostat that ignores the next N setpoint commands, used by HVAC Scheduler's write-check tests
- `NotificationCapture.groovy` — records the last notification or spoken text as `lastMessage`, used by HVAC Interlock's alert tests and Log Monitor's end-to-end test
- `LogEmitter.groovy` — logs the line a test asks for at the level it asks for (`logLine`; `logLines` for a burst, which a hub's log socket thins out), for Log Monitor's end-to-end test
- `VirtualCO2Sensor.groovy` — virtual CarbonDioxideMeasurement device reporting ppm, for the Indoor Air Quality Controller behavior test
- `VirtualSwitchPhysical.groovy` — virtual switch with physicalOn/physicalOff commands that send physical events
- `VirtualHeaterPlug.groovy` — virtual switch with a simulated power meter that can be stuck or unplugged, for the Switched Heater Thermostat behavior test
- `VirtualHealthSensor.groovy` — virtual motion and contact sensor with a settable `healthStatus`, for the Stuck Sensor Reset behavior test

## Diagnostic / introspection drivers

- `DeviceInspector.groovy` — dumps `DeviceWrapper` properties to the logs (one-shot diagnostic)
- `GenericWebsocket.groovy` — development scaffold for testing arbitrary WebSocket connections

## Platform probe drivers

Installed by the platform tests in [`apps/tests/`](../../apps/tests/README.md), beside the probe apps there. Test use only.

- `ArchitectureClaimsProbeDriver.groovy` — driver for `test-architecture-claims.sh`
- `SingleThreadedProbeDriver.groovy`, `SingleThreadedProbeChild.groovy` — drivers for `test-singlethreaded.sh`

## Companion apps

- `XfinityContactSensorMonitor.groovy` — **app** (lives here next to the drivers it watches): logs `battery`, `batteryVoltage`, `lowBattery`, and `batteryDefect` events for Xfinity contact sensors and optionally notifies

## Test runner

- `test-well-monitor-drivers.sh` — bash harness for the Well Monitor virtual-driver pair

## License

MIT — see individual source files for the full license text.

See the [full driver index](../README.md).
