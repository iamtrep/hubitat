#!/usr/bin/env bash
# Copyright (c) 2025-2026 PJ
# SPDX-License-Identifier: MIT
# TEST-LIVE: needs a reachable hub

#
# test-hfc-edges — Mode 1 behavior test
#
# Generated from apps/tests/spec-humidity-fan-controller-edges.yaml.
# Edit the spec and regenerate this file. Manual edits
# will be overwritten. The harness is scripts/lib/behavior_harness.py.
#
# Usage:
#   bash apps/tests/test-humidity-fan-controller-edges.sh                             # default hub
#   bash apps/tests/test-humidity-fan-controller-edges.sh @hubname                    # specific hub
#   bash apps/tests/test-humidity-fan-controller-edges.sh @hubname 247                # specific hub + explicit instance id
#
# Runtime budget: ~60s. Tests exceeding this must opt into RUN_SLOW_TESTS=1 per TESTING.md §1.1.
#

set -euo pipefail

# Walk up to the repo root: the directory that holds the harness.
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
while [[ "$ROOT" != "/" && ! -f "$ROOT/scripts/lib/behavior_harness.py" ]]; do
    ROOT="$(dirname "$ROOT")"
done
if [[ ! -f "$ROOT/scripts/lib/behavior_harness.py" ]]; then
    echo "Could not find scripts/lib/behavior_harness.py above ${BASH_SOURCE[0]}" >&2
    exit 2
fi

PYTHONPATH="$ROOT/scripts/lib${PYTHONPATH:+:$PYTHONPATH}" python3 - "$0" "$ROOT" "$@" <<'PYTHON_SCRIPT'
import sys
from behavior_harness import run

# ── Spec data (rendered from the spec) ───────────────────
APP_TYPE_NAME         = "Humidity-Based Fan Controller"
APP_INSTANCE_LABEL    = "test-hfc-edges"
MAKER_API_LABEL       = "test-hfce-maker"
INPUT_DEVICE_LABELS   = ["test-hfce-bath", "test-hfce-ref"]
OUTPUT_DEVICE_LABELS  = ["test-hfce-fan"]
CASES                 = [{'name': 'baseline-normal', 'setup': [{'device': 'test-hfce-fan', 'command': 'off'}, {'device': 'test-hfce-ref', 'command': 'setHumidity', 'args': [50]}, {'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [45]}], 'command_spacing_seconds': 0.5, 'timing': {'window_s': 4, 'reason': 'nothing should happen; no marker for a decision not to act'}, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'off'}]}, {'name': 'at-the-activation-threshold-stays-normal', 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [70]}], 'timing': {'window_s': 4, 'reason': 'an activation would log at once and switch after the 2s delay'}, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'above activation threshold', 'negate': True}]}, {'name': 'above-the-activation-threshold-activates', 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [71]}], 'within_s': 3.5, 'not_before_s': 1.5, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'above activation threshold: bathroom 71(\\.0+)?% \\S+ \\(reference 50(\\.0+)?% \\+ 20%\\) = 70', 'level': 'info'}]}, {'name': 'at-the-deactivation-threshold-stays-high', 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [65]}], 'timing': {'window_s': 4, 'reason': 'a deactivation would log at once and switch after the 2s delay'}, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'below deactivation threshold', 'negate': True}]}, {'name': 'below-the-deactivation-threshold-deactivates', 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [64]}], 'within_s': 3.5, 'not_before_s': 1.5, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'below deactivation threshold: bathroom 64(\\.0+)?% \\S+ \\(snapshot 50(\\.0+)?% \\+ 15%\\) = 65', 'level': 'info'}]}, {'name': 'below-the-activation-floor-stays-normal', 'setup': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [45]}, {'device': 'test-hfce-ref', 'command': 'setHumidity', 'args': [30]}], 'command_spacing_seconds': 0.5, 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [61]}], 'timing': {'window_s': 4, 'reason': 'an activation would log at once and switch after the 2s delay'}, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'above activation threshold', 'negate': True}]}, {'name': 'at-the-activation-floor-activates', 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [62]}], 'within_s': 3.5, 'not_before_s': 1.5, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'above activation threshold: bathroom 62(\\.0+)?% \\S+ \\(reference 30(\\.0+)?% \\+ 20%\\) = 50', 'level': 'info'}]}, {'name': 'at-the-deactivation-floor-stays-high', 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [58]}], 'timing': {'window_s': 4, 'reason': 'a deactivation would log at once and switch after the 2s delay'}, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'below deactivation threshold', 'negate': True}]}, {'name': 'below-the-deactivation-floor-deactivates', 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [57]}], 'within_s': 3.5, 'not_before_s': 1.5, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'below deactivation threshold: bathroom 57(\\.0+)?% \\S+ deactivation floor 58', 'level': 'info'}]}, {'name': 'a-rising-live-reference-raises-the-off-threshold', 'setup': [{'device': 'test-hfce-ref', 'command': 'setHumidity', 'args': [50]}, {'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [80]}, {'await': {'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'on', 'holds': False, 'timeout_seconds': 6}}, {'device': 'test-hfce-ref', 'command': 'setHumidity', 'args': [60]}], 'command_spacing_seconds': 0.5, 'actions': [{'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [72]}], 'within_s': 3.5, 'not_before_s': 1.5, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'below deactivation threshold: bathroom 72(\\.0+)?% \\S+ \\(live ref 60(\\.0+)?% \\+ 15%\\) = 75', 'level': 'info'}]}, {'name': 'cleanup', 'actions': [{'device': 'test-hfce-ref', 'command': 'setHumidity', 'args': [50]}, {'device': 'test-hfce-bath', 'command': 'setHumidity', 'args': [45]}], 'command_spacing_seconds': 0.5, 'timing': {'window_s': 3, 'reason': 'back to the baseline'}, 'assert': [{'device': 'test-hfce-fan', 'attribute': 'switch', 'value': 'off'}]}]
RUNTIME_BUDGET_SECONDS = 60
SLOW                  = False

run(sys.argv[1:],
    app_type_name=APP_TYPE_NAME, app_instance_label=APP_INSTANCE_LABEL,
    maker_api_label=MAKER_API_LABEL,
    input_device_labels=INPUT_DEVICE_LABELS, output_device_labels=OUTPUT_DEVICE_LABELS,
    cases=CASES, runtime_budget_seconds=RUNTIME_BUDGET_SECONDS, slow=SLOW)
PYTHON_SCRIPT
