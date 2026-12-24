#!/usr/bin/env bash
# Copyright (c) 2025-2026 PJ
# SPDX-License-Identifier: MIT
# TEST-LIVE: needs a reachable hub

#
# test-hfc-stale — Mode 1 behavior test
#
# Generated from apps/tests/spec-humidity-fan-controller-stale.yaml.
# Edit the spec and regenerate this file. Manual edits
# will be overwritten. The harness is scripts/lib/behavior_harness.py.
#
# Usage:
#   bash apps/tests/test-humidity-fan-controller-stale.sh                             # default hub
#   bash apps/tests/test-humidity-fan-controller-stale.sh @hubname                    # specific hub
#   bash apps/tests/test-humidity-fan-controller-stale.sh @hubname 247                # specific hub + explicit instance id
#
# Runtime budget: ~150s. Tests exceeding this must opt into RUN_SLOW_TESTS=1 per TESTING.md §1.1.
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
APP_INSTANCE_LABEL    = "test-hfc-stale"
MAKER_API_LABEL       = "test-hfcx-maker"
INPUT_DEVICE_LABELS   = ["test-hfcx-fresh", "test-hfcx-stale", "test-hfcx-ref", "test-hfcx-ref2"]
OUTPUT_DEVICE_LABELS  = ["test-hfcx-fan"]
CASES                 = [{'name': 'baseline-normal', 'setup': [{'device': 'test-hfcx-fan', 'command': 'off'}, {'device': 'test-hfcx-ref', 'command': 'setHumidity', 'args': [50]}, {'device': 'test-hfcx-ref2', 'command': 'setTemperature', 'args': [20]}, {'device': 'test-hfcx-ref2', 'command': 'setRelativeHumidity', 'args': [80]}, {'device': 'test-hfcx-fresh', 'command': 'setHumidity', 'args': [45]}, {'device': 'test-hfcx-stale', 'command': 'setTemperature', 'args': [20]}, {'device': 'test-hfcx-stale', 'command': 'setRelativeHumidity', 'args': [45]}], 'command_spacing_seconds': 1.0, 'timing': {'window_s': 4, 'reason': 'nothing should happen; no marker for a decision not to act'}, 'assert': [{'device': 'test-hfcx-fan', 'attribute': 'switch', 'value': 'off'}], 'allow_log_patterns': ['no humidity report in 1 min - left out']}, {'name': 'temperature-only-1', 'command_spacing_seconds': 1.0, 'actions': [{'device': 'test-hfcx-stale', 'command': 'setTemperature', 'args': [21]}, {'device': 'test-hfcx-ref2', 'command': 'setTemperature', 'args': [21]}, {'device': 'test-hfcx-fresh', 'command': 'setHumidity', 'args': [45]}, {'device': 'test-hfcx-ref', 'command': 'setHumidity', 'args': [50]}], 'timing': {'window_s': 25, 'reason': 'time passing toward the 1 min timeout'}, 'assert': [{'device': 'test-hfcx-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'No active (bathroom|reference) sensors', 'negate': True}]}, {'name': 'temperature-only-2', 'command_spacing_seconds': 1.0, 'actions': [{'device': 'test-hfcx-stale', 'command': 'setTemperature', 'args': [22]}, {'device': 'test-hfcx-ref2', 'command': 'setTemperature', 'args': [22]}, {'device': 'test-hfcx-fresh', 'command': 'setHumidity', 'args': [45]}, {'device': 'test-hfcx-ref', 'command': 'setHumidity', 'args': [50]}], 'timing': {'window_s': 18, 'reason': 'time passing toward the 1 min timeout'}, 'assert': [{'device': 'test-hfcx-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'No active (bathroom|reference) sensors', 'negate': True}]}, {'name': 'left-out-at-the-timeout-with-no-event', 'assert_logs': [{'pattern': 'test-hfcx-stale: no humidity report in 1 min - left out of the bathroom sensors', 'level': 'warn'}, {'pattern': 'test-hfcx-ref2: no humidity report in 1 min - left out of the reference sensors', 'level': 'warn'}], 'allow_log_patterns': ['no humidity report in 1 min - left out']}, {'name': 'only-valid-sensors-count', 'actions': [{'device': 'test-hfcx-fresh', 'command': 'setHumidity', 'args': [80]}], 'within_s': 1.5, 'assert_logs': [{'pattern': 'above activation threshold: bathroom 80(\\.0+)?% \\S+ \\(reference 50(\\.0+)?% \\+ 20%\\)', 'level': 'info'}]}, {'name': 'activation-delay-completes', 'within_s': 3, 'not_before_s': 1, 'assert': [{'device': 'test-hfcx-fan', 'attribute': 'switch', 'value': 'on'}]}, {'name': 'a-sensor-that-comes-back-moves-the-median', 'actions': [{'device': 'test-hfcx-stale', 'command': 'setRelativeHumidity', 'args': [46]}], 'within_s': 4, 'not_before_s': 1.5, 'assert_logs': [{'pattern': 'test-hfcx-stale reports humidity again - back in the bathroom sensors', 'level': 'info'}, {'pattern': 'below deactivation threshold: bathroom 63(\\.0+)?% ', 'level': 'info'}], 'assert': [{'device': 'test-hfcx-fan', 'attribute': 'switch', 'value': 'off'}]}, {'name': 'absolute-high-on-the-highest-sensor', 'setup': [{'device': 'test-hfcx-ref', 'command': 'setHumidity', 'args': [50]}, {'device': 'test-hfcx-fresh', 'command': 'setHumidity', 'args': [45]}], 'command_spacing_seconds': 1.0, 'setup_wait_seconds': 3, 'actions': [{'device': 'test-hfcx-stale', 'command': 'setRelativeHumidity', 'args': [92]}], 'within_s': 4, 'not_before_s': 1.5, 'assert_logs': [{'pattern': 'above activation threshold: bathroom 92(\\.0+)?% \\(highest sensor\\) \\S+ absolute high 90', 'level': 'info'}], 'assert': [{'device': 'test-hfcx-fan', 'attribute': 'switch', 'value': 'on'}]}, {'name': 'cleanup', 'command_spacing_seconds': 1.0, 'actions': [{'device': 'test-hfcx-stale', 'command': 'setRelativeHumidity', 'args': [45]}, {'device': 'test-hfcx-fresh', 'command': 'setHumidity', 'args': [45]}], 'assert': [{'device': 'test-hfcx-fan', 'attribute': 'switch', 'value': 'off'}], 'allow_log_patterns': ['no humidity report in 1 min - left out']}]
RUNTIME_BUDGET_SECONDS = 150
SLOW                  = True

run(sys.argv[1:],
    app_type_name=APP_TYPE_NAME, app_instance_label=APP_INSTANCE_LABEL,
    maker_api_label=MAKER_API_LABEL,
    input_device_labels=INPUT_DEVICE_LABELS, output_device_labels=OUTPUT_DEVICE_LABELS,
    cases=CASES, runtime_budget_seconds=RUNTIME_BUDGET_SECONDS, slow=SLOW)
PYTHON_SCRIPT
