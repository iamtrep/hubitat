<!--
Copyright (c) 2025-2026 PJ
SPDX-License-Identifier: MIT
-->

# Stelpro Drivers

Hubitat Elevation drivers for Stelpro (and the Hilo / Allia OEM variants) Zigbee thermostats.

## Drivers

- `StelproKi.groovy` — **Stelpro Ki and Orleans Zigbee Thermostat**: Zigbee thermostat for the Stelpro Ki (STZB402+) and the thermostat built into Orléans convectors (ST218)
- `StelproAllia.groovy` — **Stelpro Allia Zigbee Thermostat**: Zigbee thermostat for Allia / Stello Hilo HT402

The Allia driver is based on [Maxime Boissonneault's](https://github.com/mboisson/Hubitat-Stelpro-Allia-Thermostat), which is also in HPM ("Stelpro Allia Zigbee Thermostat"). The Ki and Orléans driver is based on [Philippe Charette's](https://github.com/Philippe-Charette/Hubitat-Stelpro-Ki-ZigBee-Thermostat).

## Allia: off and heat

The thermostat has no off mode, so `off` sets it to 5 °C and the driver remembers the previous setpoint for `heat`. That setpoint is lost if you switch the device to another driver; `heat` then uses the room temperature.

A setpoint sent by the hub while off, or a step up or down, is kept for the next `heat`. A setpoint raised at the thermostat while off starts the heat, and the mode goes back to `heat`.

## Ki and Orléans: heating state

`heatingDemand` is what the thermostat reports. When the setpoint drops below the room temperature, it can go on reporting its last demand for hours instead of 0 (seen on two Orléans). `thermostatOperatingState` is therefore `heating` from 5 % demand, unless the setpoint is at least 0.5 °C below the room temperature. Closer than that, it changes only when the demand does.

## License

Each file's header is authoritative. Both drivers derive from upstream community work and remain under the **Apache License 2.0**.

See the [full driver index](../README.md).
