#!/usr/bin/env bash
# Copyright (c) 2025-2026 PJ
# SPDX-License-Identifier: MIT
# TEST-LIVE: needs a reachable hub

#
# test-hfc-restrictions — Mode 1 behavior test
#
# Generated from apps/tests/spec-humidity-fan-controller-restrictions.yaml.
# Edit the spec and regenerate this file. Manual edits
# will be overwritten. The harness is scripts/lib/behavior_harness.py.
#
# Usage:
#   bash apps/tests/test-humidity-fan-controller-restrictions.sh                             # default hub
#   bash apps/tests/test-humidity-fan-controller-restrictions.sh @hubname                    # specific hub
#   bash apps/tests/test-humidity-fan-controller-restrictions.sh @hubname 247                # specific hub + explicit instance id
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
APP_INSTANCE_LABEL    = "test-hfc-restrictions"
MAKER_API_LABEL       = "test-hfcr-maker"
INPUT_DEVICE_LABELS   = ["test-hfcr-bath", "test-hfcr-ref", "test-hfcr-must-on", "test-hfcr-must-off", "test-hfcr-co"]
OUTPUT_DEVICE_LABELS  = ["test-hfcr-fan"]
CASES                 = [{'name': 'baseline-normal', 'setup': [{'device': 'test-hfcr-co', 'command': 'clear'}, {'device': 'test-hfcr-must-on', 'command': 'on'}, {'device': 'test-hfcr-must-off', 'command': 'off'}, {'device': 'test-hfcr-ref', 'command': 'setHumidity', 'args': [50]}, {'device': 'test-hfcr-bath', 'command': 'setHumidity', 'args': [45]}, {'device': 'test-hfcr-fan', 'command': 'off'}], 'command_spacing_seconds': 0.5, 'timing': {'window_s': 4, 'reason': 'nothing should happen; no marker for a decision not to act'}, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off'}]}, {'name': 'must-be-on-switch-off-blocks-the-fan', 'setup': [{'device': 'test-hfcr-must-on', 'command': 'off'}], 'setup_wait_seconds': 1, 'actions': [{'device': 'test-hfcr-bath', 'command': 'setHumidity', 'args': [75]}], 'until': {'log': 'Humidity state: PENDING_HIGH \\S+ HIGH'}, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'Turning on fan', 'negate': True}]}, {'name': 'must-be-on-switch-on-turns-the-fan-on', 'actions': [{'device': 'test-hfcr-must-on', 'command': 'on'}], 'within_s': 2, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'Restriction lifted while humidity is high - turning on fan', 'level': 'info'}]}, {'name': 'must-be-off-switch-on-turns-the-owned-fan-off', 'actions': [{'device': 'test-hfcr-must-off', 'command': 'on'}], 'within_s': 2, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'Restriction activated - turning off fan', 'level': 'info'}, {'pattern': 'Fan verified OFF', 'level': 'info'}]}, {'name': 'must-be-off-switch-off-turns-the-fan-back-on', 'actions': [{'device': 'test-hfcr-must-off', 'command': 'off'}], 'within_s': 2, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'Restriction lifted while humidity is high - turning on fan', 'level': 'info'}]}, {'name': 'co-turns-the-owned-fan-off', 'actions': [{'device': 'test-hfcr-co', 'command': 'detected'}], 'within_s': 2, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'Smoke or CO detected - turning off fan', 'level': 'info'}]}, {'name': 'co-clear-while-high-turns-the-fan-on', 'actions': [{'device': 'test-hfcr-co', 'command': 'clear'}], 'within_s': 2, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'Restriction lifted while humidity is high - turning on fan', 'level': 'info'}]}, {'name': 'run-floor-defers-a-restrictions-off', 'setup': [{'device': 'test-hfcr-bath', 'command': 'setHumidity', 'args': [30]}, {'await': {'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off', 'holds': False, 'timeout_seconds': 8}}], 'actions': [{'device': 'test-hfcr-fan', 'command': 'physicalOn'}, {'device': 'test-hfcr-bath', 'command': 'setHumidity', 'args': [75]}, {'await': {'log': 'Activation delay completed - transitioning to HIGH', 'timeout_seconds': 6}}, {'device': 'test-hfcr-must-off', 'command': 'on'}], 'command_spacing_seconds': 1.0, 'until': {'log': 'Off request from \\S+restriction activated\\S+ deferred'}, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'on'}], 'assert_logs': [{'pattern': 'Physical activation detected', 'level': 'info'}, {'pattern': 'Turning off fan', 'negate': True}]}, {'name': 'digital-off-while-restricted-is-left-off', 'actions': [{'device': 'test-hfcr-fan', 'command': 'off'}], 'timing': {'window_s': 3, 'reason': 'a re-assertion would follow the off within a second'}, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off'}], 'assert_logs': [{'pattern': 'deferred off \\(restriction activated\\) abandoned', 'level': 'info'}, {'pattern': 'turning it back on', 'negate': True}]}, {'name': 'cleanup', 'actions': [{'device': 'test-hfcr-must-off', 'command': 'off'}, {'device': 'test-hfcr-bath', 'command': 'setHumidity', 'args': [45]}, {'await': {'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off', 'holds': False, 'timeout_seconds': 8}}], 'command_spacing_seconds': 0.5, 'timing': {'window_s': 1, 'reason': 'the await saw the off; the fan must stay off'}, 'assert': [{'device': 'test-hfcr-fan', 'attribute': 'switch', 'value': 'off'}]}]
RUNTIME_BUDGET_SECONDS = 60
SLOW                  = False

run(sys.argv[1:],
    app_type_name=APP_TYPE_NAME, app_instance_label=APP_INSTANCE_LABEL,
    maker_api_label=MAKER_API_LABEL,
    input_device_labels=INPUT_DEVICE_LABELS, output_device_labels=OUTPUT_DEVICE_LABELS,
    cases=CASES, runtime_budget_seconds=RUNTIME_BUDGET_SECONDS, slow=SLOW)
PYTHON_SCRIPT
