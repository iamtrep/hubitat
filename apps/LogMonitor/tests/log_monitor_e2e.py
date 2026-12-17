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
import shlex
import subprocess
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
FILE_SIZE = "zz-lm-e2e-size.csv"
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
    def __init__(self, t, rig, post_read=None):
        self.t, self.rig = t, rig
        self.sim = rig.hub_ip.startswith("127.0.0.1")
        # On a sim (rig.clock.is_sim) the waits below move the sim's clock instead of sleeping; on a hub they sleep.
        self.clock = rig.clock
        self.ids = {}
        self.post_read = post_read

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
        v = {"fLabel": label, "fDedupeWindow": 0, "fMaxPerMinute": 0}
        if notify:
            # The page gives a new filter its id when it opens; the notification devices are saved under it.
            self.rig.fetch(f"/installedapp/configure/json/{self.rig.instance_id}/filterPage")
            fid = self.rig.app_state().get("editingFilterId")
            if fid is None:
                bh.die("the filter page gave the new filter no id")
            v.update({"fOutputNotify": True, f"notifyDevices_f{fid}": [self.rig.label_to_id[NOTIFY]], "fRemindAfter": 0})
        v.update(values)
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
        self.clock.pass_time(0.2)

    # ── outputs ──
    def notifications(self):
        rows = self.rig.fetch(f"/device/eventsJson/{self.rig.label_to_id[NOTIFY]}") or []
        return [r.get("value") for r in rows if r.get("name") == "lastMessage"]

    def file_rows(self, name=FILE):
        text = self.rig.local_file(name) or ""
        return list(csv.reader(io.StringIO(text)))

    def wait(self, what, probe, timeout=30):
        """Polls probe() until it gives a true value; fails the case on timeout."""
        got = self._poll(probe, timeout, 0.5)
        if not got:
            self.t.fail(f"timed out after {timeout}s waiting for {what}")
        return got

    def _poll(self, probe, timeout, interval):
        """probe() until true or `timeout` passed on the target's clock. A hub sleeps `interval` between
        reads; a sim reads once it is idle, then jumps its clock to the next due job (nothing in flight,
        so nothing changes before it)."""
        c = self.clock
        if not c.is_sim:
            deadline = time.time() + timeout
            while True:
                got = probe()
                if got or time.time() > deadline:
                    return got
                time.sleep(interval)
        c.settle()
        deadline = c.now() + timeout
        while True:
            got = probe()
            if got:
                return got
            now = c.now()
            if now >= deadline:
                return None
            c.wait_change(deadline - now)

    def warm_up(self, prefix):
        """Logs a new line every 2 s until one reaches the file; returns the try it took."""
        for k in range(45):
            self.emit(EMIT, "info", f"{tag(prefix + str(k))} warm-up")
            if self.wait_quiet(lambda: [r for r in self.file_rows() if r and f"LMT{RUN}-{prefix}" in r[-1]], 2):
                return k + 1
        bh.die("no warm-up line reached the file in 90 s: the bridge is not passing lines")

    def incident_count(self, filter_id):
        incs = ((self.rig.app_state().get("drainState") or {}).get("incidents")) or {}
        return max([int(i.get("count") or 0) for i in incs.values() if str(i.get("filterId")) == str(filter_id)] or [0])

    def bridge_count(self, key):
        bc = ((self.rig.app_state().get("drainState") or {}).get("bridgeCounts")) or {}
        return sum(int(((c or {}).get("counts") or {}).get(key) or 0) for c in bc.values())   # {dni: {counts:, since:}}

    def wait_quiet(self, probe, timeout):
        """As wait, but a timeout is no failure: for a retry loop's single try."""
        return self._poll(probe, timeout, 0.25)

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

    def post_bodies(self):
        """The bodies POSTed so far: the local server's on a sim, else what --post-read prints."""
        if not self.post_read:
            return list(Post.bodies)
        r = subprocess.run(shlex.split(self.post_read), capture_output=True, text=True, timeout=60)
        if r.returncode != 0:
            bh.die(f"--post-read exited {r.returncode}: {r.stderr.strip()[:300]}")
        return [x.get("body") or "" for x in json.loads(r.stdout or "[]")]

    def posted(self, needle, timeout=30):
        """The msg of each POST whose msg holds needle."""
        def probe():
            out = []
            for b in self.post_bodies():
                try:
                    msg = json.loads(b).get("msg") or ""
                except ValueError:
                    continue
                if needle in msg:
                    out.append(msg)
            return out
        return self.wait(f"a POST with {needle!r}", probe, timeout)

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


def take_opt(args, name):
    """Removes `name value` from args; the value, or None."""
    if name not in args:
        return None
    i = args.index(name)
    if i + 1 >= len(args):
        bh.die(f"{name} needs a value")
    value = args[i + 1]
    del args[i:i + 2]
    return value


CODE = [("app", APP_TYPE, "apps/LogMonitor/LogMonitor.groovy"), ("driver", "Log Monitor Bridge", "apps/LogMonitor/LogMonitorBridge.groovy")]


def swap_code(t, rig, project_root, ref):
    """Puts the app's and the bridge's code as committed at ref (None: this checkout's) on the hub."""
    for kind, name, rel in CODE:
        if ref:
            r = subprocess.run(["git", "-C", project_root, "show", f"{ref}:{rel}"], capture_output=True, text=True)
            if r.returncode:
                bh.die(f"{rel} at {ref}: {r.stderr.strip()}")
            src = r.stdout
        else:
            with open(f"{project_root}/{rel}") as f:
                src = f.read()
        err = rig.update_code(kind, name, src)
        if err:
            bh.die(f"could not update {name}: {err}")
    t.ok(f"app and bridge code replaced with {ref or 'this checkout'}'s")


def main(argv):
    project_root, args = argv[1], list(argv[2:])
    post_url, post_read = take_opt(args, "--post-url"), take_opt(args, "--post-read")
    # --upgrade-from REF: the filters are saved by the code committed at REF, and the cases after them run
    # on this checkout's code, as after an update
    upgrade_from = take_opt(args, "--upgrade-from")
    if bool(post_url) != bool(post_read):
        bh.die("--post-url and --post-read go together")
    start = time.time()
    t, rig, _ = bh.open_rig(project_root, args, app_type_name=APP_TYPE, app_instance_label=LABEL,
                            maker_api_label=MAKER, device_labels=[EMIT, EMIT2, NOTIFY], runtime_budget_seconds=240)
    e = E2E(t, rig, post_read)
    em, em2, cap = rig.label_to_id[EMIT], rig.label_to_id[EMIT2], rig.label_to_id[NOTIFY]
    if upgrade_from:
        t.section(f"Code as committed at {upgrade_from}")
        swap_code(t, rig, project_root, upgrade_from)

    t.section("Filters")
    e.clear_filters()
    err = rig.app_settings({"logFileMaxKb": 512})          # a run that stopped early may have left it low
    if err:
        bh.die(f"could not reset the file size limit: {err}")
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
    fi = e.add_filter("e2e incident", {"fLevels": ["warn"], "fDeviceIds": em, "fIncludePattern": f"LMT{RUN}-I",
                                       "fDedupeWindow": 120, "fRemindAfter": 60}, notify=True)
    fs = e.add_filter("e2e size", {"fLevels": ["warn"], "fDeviceIds": em, "fIncludePattern": f"LMT{RUN}-S",
                                   "fOutputLog": True, "fLogFile": FILE_SIZE})
    server = None
    fp = None
    if e.sim and not post_url:
        server = HTTPServer(("127.0.0.1", 0), Post)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        post_url = f"http://127.0.0.1:{server.server_port}/lm"
    if post_url:
        fp = e.add_filter("e2e post", {"fLevels": ["warn"], "fDeviceIds": em, "fIncludePattern": f"LMT{RUN}",
                                       "fOutputHttp": True, "fHttpUrl": post_url})
    t.ok(f"filters made: notify {fn}, file {ff}" + (f", post {fp}" if fp else ""))
    if upgrade_from:
        swap_code(t, rig, project_root, None)
    every = [x for x in (fn, ff, fd, fo, fi, fs, fp) if x]
    own0 = e.count("e.ownLine")

    t.section("Pipeline ready")
    # The bridge connects 60 s after a hub start (a fresh sim has just started), and a filter save
    # makes it fetch the watched levels again. Each try logs a new line, until one reaches the file.
    t.ok(f"a warm-up line reached the file (try {e.warm_up('w')})")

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
    if fp and e.posted(tag(1)):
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
    posts = e.posted(tag(6)) if fp else None
    if posts:
        if text in posts:
            t.ok("the same text arrives as logged in the POST")
        else:
            t.fail(f"POST text changed: {posts[0]!r}")

    t.section("Masking")
    e.emit(EMIT, "warn", f"{tag(7)} login password=hunter2 token=abc123def456")
    got, rows = e.notified(tag(7)), e.row(tag(7))
    own = e.wait("the app's own log line for the masked line", lambda: e.own_log(tag(7)))
    posts = e.posted(tag(7)) if fp else []
    leaks = [s for s in (got or []) + [r[-1] for r in (rows or [])] + (own or []) + (posts or []) if "hunter2" in s or "abc123def456" in s]
    if got and rows and own and (posts or not fp):
        if leaks:
            t.fail(f"a secret reached an output: {leaks[0]!r}")
        else:
            t.ok("a password and a token are masked in the notification, the file, " + ("the POST " if fp else "")
                 + "and the app's own log")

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

    t.section("Held-back lines in their incident")
    held0, merged0 = e.count(f"f:{fi}:limitedForIncident"), e.count(f"f:{fi}:merged")
    for _ in range(3):
        e.emit(EMIT, "warn", f"{tag('I1')} keeps coming back")
    if e.notified("e2e incident: [") and e.wait("two repeats held back and merged into the incident",
                                                 lambda: e.count(f"f:{fi}:limitedForIncident") >= held0 + 2
                                                 and e.count(f"f:{fi}:merged") >= merged0 + 2, COUNT_WAIT):
        t.ok("repeats held back by dedupe still count in their incident")
        if e.wait("the incident to count 3", lambda: e.incident_count(fi) >= 3, COUNT_WAIT):
            t.ok("the incident counts every occurrence")
        if e.sim and e.settled(every) is not None:
            n = sum(1 for m in e.notifications() if (m or "").startswith("e2e incident: ") and tag("I1") in m)
            if n == 1 and e.incident_count(fi) == 3:
                t.ok("the incident sent one notification")
            else:
                t.fail(f"{n} notifications and an incident count of {e.incident_count(fi)}, not 1 and 3")

    t.section("File size cut")
    err = rig.app_settings({"logFileMaxKb": 16})
    if err:
        t.fail(f"could not set the file size limit: {err}")
    else:
        e.warm_up("sw")                      # the save restarts the bridge's watch
        # Rows already written that a later write drops are not counted as cut: only new rows that do
        # not fit are (cutBySize). So the case checks the file itself.
        pad = "x" * 300
        for k in range(1, 71):
            e.emit(EMIT, "warn", f"{tag('S' + str(k))} {pad}")
        if e.row(tag("S70") + " ", FILE_SIZE, 60):
            text = rig.local_file(FILE_SIZE) or ""
            size = len(text.encode("utf-8"))
            first = [r for r in e.file_rows(FILE_SIZE) if r and tag("S1") + " " in r[-1]]
            if size <= 16 * 1024 and not first:
                t.ok(f"past 16 KB the oldest rows go and the newest stays ({size} bytes)")
            else:
                t.fail(f"the file is {size} bytes and its first row is {'kept' if first else 'gone'}")
        rig.app_settings({"logFileMaxKb": 512})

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
        own_dev0 = e.bridge_count("ownDevice")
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
            if e.wait("the bridge's own line after the reconnect to be left out",
                      lambda: e.bridge_count("ownDevice") > own_dev0, COUNT_WAIT):
                t.ok("the bridge leaves out its own device's line (WebSocket connected)")
            if e.gaps() == gaps0 + 1:
                t.ok("the close shows on the main page as one more gap")
            else:
                t.fail(f"the main page shows {e.gaps()} gaps, not {gaps0 + 1}")

    if fp:
        t.section("POST URL with encryption off, then back on")
        for on, n in ((False, 30), (True, 31)):
            mode = "back on" if on else "off"
            err = e.rig.app_settings({"encryptSecrets": on})
            f = next((x for x in e.filters() if str(x.get("id")) == fp), {})
            if err:
                t.fail(f"{mode}: the setting was not saved: {err}")
            elif on and f.get("httpUrlEnc") and not f.get("httpUrl"):
                t.ok("back on: the URL is encrypted again, the plain copy removed")
            elif not on and f.get("httpUrl") == post_url and not f.get("httpUrlEnc"):
                t.ok("off: the URL is in the filter in plain text, the encrypted copy removed")
            else:
                t.fail(f"{mode}: the filter holds {sorted(k for k in f if k.startswith('httpUrl'))}")
            e.emit(EMIT, "warn", f"{tag(n)} posted with encryption {mode}")
            if e.posted(tag(n)):
                t.ok(f"{mode}: the line is POSTed")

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
