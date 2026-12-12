#!/usr/bin/env bash
# Copyright (c) 2026 PJ
# SPDX-License-Identifier: MIT
# TEST-LIVE: needs a reachable hub

#
# Log Monitor end to end: log lines from test devices through the real bridge to the
# notification, file and POST outputs (log_monitor_e2e.py; rig: spec-log-monitor.yaml).
#
# Usage:
#   bash apps/LogMonitor/tests/test-log-monitor-e2e.sh             # default hub
#   bash apps/LogMonitor/tests/test-log-monitor-e2e.sh @hubname
#   bash apps/LogMonitor/tests/test-log-monitor-e2e.sh @hubname --post-url URL --post-read 'CMD'
#   bash apps/LogMonitor/tests/test-log-monitor-e2e.sh --upgrade-from REF   # filters saved by REF's code, the rest on this checkout's
#
# A sim run POSTs to a server of its own. A hub run checks the POST output only with both
# options: URL is an address the hub can reach that answers 200, and CMD prints, as JSON, a
# list of the requests that reached it so far, each with its "body" as text.
#

set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
while [[ "$ROOT" != "/" && ! -f "$ROOT/scripts/lib/behavior_harness.py" ]]; do
    ROOT="$(dirname "$ROOT")"
done
if [[ ! -f "$ROOT/scripts/lib/behavior_harness.py" ]]; then
    echo "Could not find scripts/lib/behavior_harness.py above ${BASH_SOURCE[0]}" >&2
    exit 2
fi

PYTHONPATH="$ROOT/scripts/lib${PYTHONPATH:+:$PYTHONPATH}" exec python3 "$(dirname "${BASH_SOURCE[0]}")/log_monitor_e2e.py" "$ROOT" "$@"
