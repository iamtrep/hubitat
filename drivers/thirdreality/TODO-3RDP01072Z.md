<!--
Copyright (c) 2026 PJ
SPDX-License-Identifier: MIT
-->

# Third Reality Dual Smart Plug (3RDP01072Z) — TODO

Remaining before release:

## Hardware validation (blocks mirror publish)
- [x] **Scaling under load.** Verified on a live load — V·I·PF is internally consistent
      with reported power, confirming voltage, current, power, and PF all scale correctly.
      Divisors: V÷10, I÷1000, P÷10, energy÷1000 (Wh→kWh).
- [x] **Power factor under real load.** Real PF passes through above the idle-power clamp.
- [ ] **Report flood reduction.** Re-capture Zigbee traffic and diff the per-device
      0x0B04 frame count against the pre-driver baseline to confirm the reporting profile
      (min 10 s, frequency reporting off, voltage on EP01 only, wide deltas) quieted the
      idle stream.

## Phase 2 — proprietary 0xFF03 features (mfg 0x1407)
- [ ] Per-outlet countdown timers (attr 0x0001 on→off, 0x0002 off→on) as preferences.
- [ ] `resetEnergy` end-to-end: writes attr 0x0000 per endpoint and captures the
      driver-side offset. Verify the offset math against the metering summation.
- [x] LED brightness readback (genBasic 0xFF01) — round-trips with mfg 0x1407 on firmware 1.00.52.
- [x] Per-outlet power rise/drop alerts (0x0040/0x0041) and metering-only mode (0x0050) as preferences.
- [ ] Exercise a threshold crossing on the plug.
- [ ] On plug firmware 1.00.60 or later, once Hubitat offers it: write metering-only mode, and read
      overload protection (0x0060) before adding a setting for it.

## After validation
- [x] Mirror-publish to the other hubs.

Not reconciled as of 2026-11-13: this box is checked while "Report flood reduction" above, under a heading that says it blocks the publish, is not.
