# Copyright (c) 2026 PJ
# SPDX-License-Identifier: MIT

"""Log Monitor end to end: a line logged by a test device goes through the real bridge and the
app to its outputs (test-log-monitor-e2e.sh runs this; the rig is spec-log-monitor.yaml).

The test reads only what the app produced: the Notification Capture's events, the File
Manager file and the app's saved counters, never the log socket. Every case waits on a
barrier (a counter, a notification, a file row) with a timeout that fails it. A claim that
something does not happen is checked only on a sim, once the app's counters show every line
of the case handled; a hub case checks only what arrived. Lines go out one at a time, far
below the hub's lossless rate.

The lines are warn and info, never error: another hub's Log Monitor may watch this hub through
a bridge, and an "all errors" filter there would notify a person. Log Monitor is a single
instance app, so the hub run needs a hub with no Log Monitor of its own.
"""
from __future__ import annotations

import csv
import io
import json
import re
import sys
import threading
import time
import urllib.request
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer

import behavior_harness as bh

APP_TYPE = "Log Monitor"
LABEL = "zz Log Monitor e2e"
MAKER = "zz LM Maker API"
EMIT, EMIT2, NOTIFY = "zz LM Emitter", "zz LM Emitter 2", "zz LM Notify"
FILE = "zz-lm-e2e.csv"
FILE_DEDUPE = "zz-lm-e2e-dedupe.csv"
FILE_OWN = "zz-lm-e2e-own.csv"
FILE_BURST = "zz-lm-e2e-burst.csv"
NOTIFY_LABEL = "e2e notify & it's <ok>"
# The app saves its counts when a notification, incident or POST backoff changes, else once a minute:
# a barrier on a count alone waits past that minute.
COUNT_WAIT = 75
RUN = uuid.uuid4().hex[:6]          # a tag prefix per run: rows and notifications of earlier runs never match


def tag(n):
    return f"LMT{RUN}-{n}"


class Post(BaseHTTPRequestHandler):
    bodies: list = []

    def do_POST(self):
        Post.bodies.append(self.rfile.read(int(self.headers.get("Content-Length") or 0)).decode("utf-8", "replace"))
        self.send_response(200)
        self.end_headers()

    def log_message(self, *a):
        pass


class E2E:
    def __init__(self, t, rig):
        self.t, self.rig = t, rig
        self.sim = rig.hub_ip.startswith("127.0.0.1")
        self.ids = {}

    # ── the app's records ──
    def filters(self):
        return self.rig.app_state().get("filters") or []

    def counts(self):
        return ((self.rig.app_state().get("drainState") or {}).get("counts")) or {}

    def clear_filters(self):
        for f in self.filters():
            self.rig.follow_href("mainPage", "deleteFilter", "deleteFilterPage", {"filterId": f["id"]})
        left = self.filters()
        if left:
            bh.die(f"could not delete the test instance's filters: {[f.get('label') for f in left]}")

    def add_filter(self, label, values, notify=False):
        n = len(self.filters())
        v = {"fLabel": label, "fDedupeWindow": 0, "fMaxPerMinute": 0, **values}
        if notify:
            v.update({"fOutputNotify": True, f"notifyDevices_{n}": [self.rig.label_to_id[NOTIFY]], "fRemindAfter": 0})
        err = self.rig.save_page("filterPage", v)
        f = next((f for f in self.filters() if f.get("label") == label), None)
        if err or f is None:
            bh.die(f"filter {label} not saved: {err or 'not in state'}")
        self.ids[label] = str(f["id"])
        return self.ids[label]

    # ── inputs ──
    def emit(self, device, level, msg):
        if "," in msg:
            raise ValueError("Maker API splits command arguments at commas")
        if not self.rig.maker_send(self.rig.label_to_id[device], "logLine", [level, msg]):
            self.t.fail(f"{device} logLine({level}, {msg}) refused")
        time.sleep(0.2)

    # ── outputs ──
    def notifications(self):
        rows = self.rig.fetch(f"/device/eventsJson/{self.rig.label_to_id[NOTIFY]}") or []
        return [r.get("value") for r in rows if r.get("name") == "lastMessage"]

    def file_rows(self, name=FILE):
        text = self.rig.local_file(name) or ""
        return list(csv.reader(io.StringIO(text)))

    def wait(self, what, probe, timeout=30):
        """Polls probe() until it gives a true value; fails the case on timeout."""
        deadline = time.time() + timeout
        while True:
            got = probe()
            if got:
                return got
            if time.time() > deadline:
                self.t.fail(f"timed out after {timeout}s waiting for {what}")
                return None
            time.sleep(0.5)

    def wait_quiet(self, probe, timeout):
        """As wait, but a timeout is no failure: for a retry loop's single try."""
        deadline = time.time() + timeout
        while time.time() <= deadline:
            got = probe()
            if got:
                return got
            time.sleep(0.25)
        return None

    def gaps(self):
        """The gaps the main page shows for the local bridge (0 when none)."""
        cfg = self.rig.fetch(f"/installedapp/configure/json/{self.rig.instance_id}") or {}
        for sec in (cfg.get("configPage") or {}).get("sections") or []:
            for b in sec.get("body") or []:
                m = re.search(r"^local .*?(?:(\d+) gaps?)?", b.get("description") or "", re.S)
                if m and (b.get("description") or "").startswith("local "):
                    g = re.search(r"(\d+) gaps? \(", b["description"])
                    return int(g.group(1)) if g else 0
        return 0

    def sim_faults(self, rules):
        req = urllib.request.Request(f"http://{self.rig.hub_ip}/sim/logsocket-faults", data=json.dumps({"rules": rules}).encode(),
                                     headers={"Content-Type": "application/json"})
        with self.rig.opener.open(req, timeout=10) as r:
            if r.status != 200:
                bh.die(f"the sim refused the socket faults: {r.status}")

    def notified(self, needle, timeout=30):
        return self.wait(f"a notification with {needle!r}", lambda: [m for m in self.notifications() if needle in (m or "")], timeout)

    def row(self, needle, name=FILE, timeout=30):
        return self.wait(f"a row with {needle!r} in {name}", lambda: [r for r in self.file_rows(name) if r and needle in r[-1]], timeout)

    def count(self, key):
        return int(self.counts().get(key) or 0)

    def own_log(self, needle):
        """The app's own past log lines that contain needle."""
        rows = self.rig.fetch("/logs/past/json") or []
        mark = f"app|{self.rig.instance_id}|"
        return [r for r in rows if isinstance(r, str) and mark in r and needle in r]

    def settled(self, filter_ids, timeout=COUNT_WAIT):
        """Claim 1 for the filters: every line each one saw is accounted for, nothing pending."""
        def balanced():
            c = self.counts()
            n = lambda k: int(c.get(k) or 0)
            for fid in filter_ids:
                f = f"f:{fid}:"
                seen = sum(n(f + k) for k in ("otherBridge", "patternError", "patternTimeout", "failed", "noMatch",
                                              "taken", "limitedForIncident", "limitedDropped"))
                outs = sum(n(f + k) for k in ("workDropped", "executed", "filterGone", "itemFailed"))
                if n(f + "seen") != seen or n(f + "taken") + n(f + "limitedForIncident") != outs:
                    return None
            return c
        return self.wait(f"the counts of filters {filter_ids} to balance", balanced, timeout)


def main(argv):
    project_root, args = argv[1], argv[2:]
    start = time.time()
    t, rig, _ = bh.open_rig(project_root, args, app_type_name=APP_TYPE, app_instance_label=LABEL,
                            maker_api_label=MAKER, device_labels=[EMIT, EMIT2, NOTIFY], runtime_budget_seconds=240)
    e = E2E(t, rig)
    em, em2, cap = rig.label_to_id[EMIT], rig.label_to_id[EMIT2], rig.label_to_id[NOTIFY]

    t.section("Filters")
    e.clear_filters()
    fn = e.add_filter(NOTIFY_LABEL, {"fLevels": ["warn"], "fDeviceIds": f"{em},{cap}", "fIncludePattern": f"LMT{RUN}",
                                     "fExcludePattern": "SKIP"}, notify=True)
    ff = e.add_filter("e2e file", {"fLevels": ["info", "warn", "error"], "fDeviceIds": f"{em},{em2}",
                                   "fExcludeDeviceIds": em2, "fIncludePattern": f"LMT{RUN}",
                                   "fOutputLog": True, "fLogFile": FILE})
    fd = e.add_filter("e2e dedupe", {"fLevels": ["warn"], "fDeviceIds": em, "fIncludePattern": f"LMT{RUN}-D",
                                     "fDedupeWindow": 120, "fOutputLog": True, "fLogFile": FILE_DEDUPE})
    fo = e.add_filter("e2e own app", {"fMonitorDev": False, "fMonitorApp": True, "fMonitorSys": False, "fLevels": ["info"],
                                      "fAppIds": str(rig.instance_id), "fIncludePattern": f"LMT{RUN}",
                                      "fOutputLog": True, "fLogFile": FILE_OWN})
    server = None
    fp = None
    if e.sim:
        server = HTTPServer(("127.0.0.1", 0), Post)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        fp = e.add_filter("e2e post", {"fLevels": ["warn"], "fDeviceIds": em, "fIncludePattern": f"LMT{RUN}",
                                       "fOutputHttp": True, "fHttpUrl": f"http://127.0.0.1:{server.server_port}/lm"})
    t.ok(f"filters made: notify {fn}, file {ff}" + (f", post {fp}" if fp else ""))
    every = [x for x in (fn, ff, fd, fo, fp) if x]
    own0 = e.count("e.ownLine")

    t.section("Pipeline ready")
    # The bridge connects 60 s after a hub start (a fresh sim has just started), and a filter save
    # makes it fetch the watched levels again. Each try logs a new line, until one reaches the file.
    ready = None
    for k in range(45):
        e.emit(EMIT, "info", f"{tag('w' + str(k))} warm-up")
        ready = e.wait_quiet(lambda: [r for r in e.file_rows() if r and f"LMT{RUN}-w" in r[-1]], 2)
        if ready:
            break
    if not ready:
        bh.die("no warm-up line reached the file in 90 s: the bridge is not passing lines")
    t.ok(f"a warm-up line reached the file (try {k + 1})")

    t.section("Levels and outputs")
    e.emit(EMIT, "warn", f"{tag(1)} boiler fault")
    e.emit(EMIT, "info", f"{tag(2)} boiler idle")
    got = e.notified(tag(1))
    if got:
        t.ok("a warn line is notified")
        if got[0].startswith(f"{NOTIFY_LABEL}: ["):
            t.ok("the notification starts with the filter's label as written")
        else:
            t.fail(f"the label changed in the notification: {got[0]!r}")
    if e.row(tag(1)) and e.row(tag(2)):
        t.ok("warn and info lines reach the file")
    if fp and e.wait("the POST of the warn line", lambda: [b for b in Post.bodies if tag(1) in b]):
        t.ok("the warn line is POSTed")

    t.section("Patterns and device lists")
    e.emit(EMIT, "warn", f"{tag(3)} SKIP this one")
    e.emit(EMIT2, "warn", f"{tag(4)} from the excluded emitter")
    e.emit(EMIT, "warn", f"{tag(5)} after the skipped ones")
    if e.notified(tag(5)) and e.row(tag(5)):
        t.ok("a line after the excluded ones is handled")
    if e.sim:
        if e.settled(every) is not None:
            if any(tag(3) in (m or "") for m in e.notifications()):
                t.fail("an excluded pattern was notified")
            else:
                t.ok("an excluded pattern is not notified")
            if any(r and tag(4) in r[-1] for r in e.file_rows()):
                t.fail("a device in both lists reached the file: the exclusion must win")
            else:
                t.ok("a device in the include and exclude lists is excluded")

    t.section("Text end to end")
    text = f"{tag(6)} it's A&B <c> \"q\""
    e.emit(EMIT, "warn", text)
    got = e.notified(tag(6))
    if got:
        if any(text in m for m in got):
            t.ok("an apostrophe, ampersand, angle brackets and quotes arrive as logged in the notification")
        else:
            t.fail(f"notification text changed: {got[0]!r}")
    rows = e.row(tag(6))
    if rows:
        if rows[0][-1] == text:
            t.ok("the same text arrives as logged in the file")
        else:
            t.fail(f"file text changed: {rows[0][-1]!r}")

    t.section("Masking")
    e.emit(EMIT, "warn", f"{tag(7)} login password=hunter2 token=abc123def456")
    got, rows = e.notified(tag(7)), e.row(tag(7))
    own = e.wait("the app's own log line for the masked line", lambda: e.own_log(tag(7)))
    leaks = [s for s in (got or []) + [r[-1] for r in (rows or [])] + (own or []) if "hunter2" in s or "abc123def456" in s]
    if got and rows and own:
        if leaks:
            t.fail(f"a secret reached an output: {leaks[0]!r}")
        else:
            t.ok("a password and a token are masked in the notification, the file and the app's own log")

    t.section("Line breaks")
    e.emit(EMIT, "warn", f"{tag(11)} first\\nsecond")   # the emitter turns a backslash and n into a line break
    rows = e.row(tag(11))
    if rows:
        if rows[0][-1] == f"{tag(11)} first second":
            t.ok("a line break becomes a space: the row stays one line")
        else:
            t.fail(f"line break row: {rows[0][-1]!r}")

    t.section("Dedupe")
    held0 = e.count(f"f:{fd}:limitedDropped")
    e.emit(EMIT, "warn", f"{tag('D1')} repeated")
    e.emit(EMIT, "warn", f"{tag('D1')} repeated")
    if e.row(tag("D1"), FILE_DEDUPE) and e.wait("the repeat to be held back", lambda: e.count(f"f:{fd}:limitedDropped") > held0, COUNT_WAIT):
        t.ok("a repeat inside the dedupe window is held back")
        if e.sim and e.settled(every) is not None:
            n = sum(1 for r in e.file_rows(FILE_DEDUPE) if r and tag("D1") in r[-1])
            if n == 1 and e.count(f"f:{fd}:limitedDropped") == held0 + 1:
                t.ok("it reaches the file once")
            else:
                t.fail(f"{n} rows and {e.count(f'f:{fd}:limitedDropped') - held0} held back, not 1 and 1")

    t.section("Loop guards")
    guarded0 = e.count(f"f:{fn}:loopGuarded")
    if not rig.maker_send(cap, "setFailing", ["log"]):
        t.fail("setFailing(log) refused")
    e.emit(EMIT, "warn", f"{tag(12)} the notifier reports its failure")
    if e.wait("the notifier's own line to be loop guarded", lambda: e.count(f"f:{fn}:loopGuarded") > guarded0, COUNT_WAIT):
        t.ok("a line from the notification device is not notified back to it")
    rig.maker_send(cap, "setFailing", ["false"])
    if e.wait("the app's own lines to be counted", lambda: e.count("e.ownLine") > own0, COUNT_WAIT):
        t.ok("the app's own lines are left out before any filter")
    if e.sim and e.settled(every) is not None:
        if e.count(f"f:{fn}:loopGuarded") != guarded0 + 1:
            t.fail(f"{e.count(f'f:{fn}:loopGuarded') - guarded0} lines loop guarded, not 1")
        own_rows = [r for r in e.file_rows(FILE_OWN) if r and f"LMT{RUN}" in r[-1]]
        if own_rows:
            t.fail(f"an app's own line reached a filter that watches it: {own_rows[0][-1]!r}")
        else:
            t.ok("no own line reached a filter that watches the app")

    t.section("Patterns refused on save")
    for label, pattern, why in (("e2e bad pattern", "(", "does not compile"), ("e2e slow pattern", ".*.*.*.*.*=Q", "is too slow")):
        err = rig.save_page("filterPage", {"fLabel": label, "fLevels": ["warn"], "fIncludePattern": pattern})
        saved = [f for f in e.filters() if f.get("label") == label]
        note = rig.app_state().get("filterError") or ""
        if err:
            t.fail(f"{label}: {err}")
        elif saved:
            t.fail(f"a new filter whose pattern {why} was saved as {saved[0].get('includePattern')!r}")
        elif "not saved" in note:
            t.ok(f"a new filter whose pattern {why} is not saved, and the main page says so")
        else:
            t.fail(f"{label}: not saved, but no notice: {note!r}")

    if e.sim:
        t.section("A burst with no rate limit (sim)")
        fb = e.add_filter("e2e burst", {"fLevels": ["warn"], "fDeviceIds": em, "fIncludePattern": f"{tag(14)} ",
                                        "fOutputLog": True, "fLogFile": FILE_BURST})
        every.append(fb)
        if not rig.maker_send(em, "logLines", ["warn", f"{tag(14)} burst", 40]):
            t.fail("logLines refused")
        rows = e.wait("40 burst rows", lambda: (lambda r: r if len(r) >= 40 else None)(
            [r for r in e.file_rows(FILE_BURST) if r and f"{tag(14)} " in r[-1]]))
        if rows and e.settled(every) is not None:
            got = sorted(int(r[-1].rsplit("#", 1)[1]) for r in e.file_rows(FILE_BURST) if r and f"{tag(14)} " in r[-1])
            if got == list(range(1, 41)):
                t.ok("40 lines logged at once with no rate limit each reach the file once")
            else:
                t.fail(f"burst rows: {got}")

        t.section("A dropped line and a socket close (sim)")
        gaps0 = e.gaps()
        e.sim_faults([{"match": tag(8), "action": "drop"}, {"match": tag(9), "action": "close", "times": 1}])
        e.emit(EMIT, "warn", f"{tag(8)} dropped on the socket")
        e.emit(EMIT, "warn", f"{tag(9)} closes the socket")
        # The bridge reconnects on its own; each try logs a new line, until one is notified.
        back = None
        for k in range(30):
            e.emit(EMIT, "warn", f"{tag('r' + str(k))} after the close")
            back = e.wait_quiet(lambda: [m for m in e.notifications() if f"LMT{RUN}-r" in (m or "")], 2)
            if back:
                break
        e.sim_faults([])
        if not back:
            t.fail("no line came through within 60 s of the socket close: the bridge did not reconnect")
        elif e.settled(every) is not None:
            sent = e.notifications()
            lost = [n for n in (8, 9) if any(f"{tag(n)} " in (m or "") for m in sent)]
            twice = [n for n in (1, 5, 6, 7) if sum(f"{tag(n)} " in (m or "") for m in sent) != 1]
            if lost:
                t.fail(f"lines the socket never sent were notified: {lost}")
            elif twice:
                t.fail(f"lines not notified exactly once across the break: {twice}")
            else:
                t.ok("across a dropped line and a socket close, nothing is notified twice and nothing invented")
            if e.gaps() == gaps0 + 1:
                t.ok("the close shows on the main page as one more gap")
            else:
                t.fail(f"the main page shows {e.gaps()} gaps, not {gaps0 + 1}")

    t.section("Accounting")
    if e.settled(every):
        t.ok("every line each filter saw is accounted for")

    if server:
        server.shutdown()
    elapsed = int(time.time() - start)
    print(f"\n{t.passed} passed, {t.failed} failed, {t.warnings} warnings (in {elapsed}s)")
    sys.exit(0 if t.failed == 0 else 1)


if __name__ == "__main__":
    main(sys.argv)
