# Copyright (c) 2025-2026 PJ
# SPDX-License-Identifier: MIT

"""Offline tests for scripts/lib/behavior_harness.py: what makes a case fail.

A fake rig stands in for the hub, and the real LogCapture and EventCapture
filters run over lines put into them directly (no socket is opened).
"""
import io
import json
import os
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "lib"))

import behavior_harness as h
from eventsocket import EventCapture
from logsocket import LogCapture


class FakeRig:
    def __init__(self, send_ok=True, button_ok=True, settings_err=None, mode_err=None, attr=None):
        self.send_ok, self.button_ok = send_ok, button_ok
        self.settings_err, self.mode_err, self.attr = settings_err, mode_err, attr
        self.instance_id = 10
        self.label_to_id = {"test-pump": "7", "test-pump-active": "8"}
        self.all_apps = [{"id": 10, "name": "SUT"}, {"id": 11, "name": "Other"},
                         {"id": 12, "name": "Twin"}, {"id": 13, "name": "Twin"}]
        self.buttons = []

    def maker_send(self, device_id, command, args=None): return self.send_ok
    def app_settings(self, changes): return self.settings_err
    def set_mode(self, name): return self.mode_err
    def current_attribute(self, label, attr): return self.attr
    def app_id_for(self, target): return h.Rig.app_id_for(self, target)

    def app_button(self, name, app_id=None):
        self.buttons.append(app_id)
        return self.button_ok


def tally():
    return h.Tally(out=io.StringIO())


def step(step, rig, clock=None):
    t = tally()
    ticks = iter(clock or [0, 100])
    h.run_step(step, "action", rig, t, h.WallClock(sleep=lambda s: None, now=lambda: next(ticks)))
    return t


def logs(*lines):
    cap = LogCapture(hub_ip="192.0.2.1")
    for name, level, msg in lines:
        cap._messages.append({"name": name, "level": level, "msg": msg, "id": 1})
    return cap


def events(*evts):
    cap = EventCapture(hub_ip="192.0.2.1")
    for display, dev_id, name, value in evts:
        cap._events.append({"displayName": display, "deviceId": dev_id, "name": name, "value": value})
    return cap


def test_accepted_steps_do_not_fail():
    for s in ({"device": "test-pump", "command": "on"}, {"button": "btnRun"},
              {"settings": {"x": 1}}, {"mode": "Away"}):
        t = step(s, FakeRig())
        assert (t.failed, t.warnings) == (0, 0), s


def test_refused_device_command_fails():
    assert step({"device": "test-pump", "command": "off"}, FakeRig(send_ok=False)).failed == 1


def test_refused_button_settings_and_mode_fail():
    assert step({"button": "btnRun"}, FakeRig(button_ok=False)).failed == 1
    assert step({"settings": {"x": 1}}, FakeRig(settings_err="did not land")).failed == 1
    assert step({"mode": "Away"}, FakeRig(mode_err="hub mode 'Away' not found")).failed == 1


def test_button_target_app_resolves_a_label():
    rig = FakeRig()
    assert step({"button": "b", "target_app": "Other"}, rig).failed == 0
    assert step({"button": "b", "target_app": 99}, rig).failed == 0
    assert step({"button": "b"}, rig).failed == 0
    assert rig.buttons == [11, 99, 10]


def test_button_unknown_or_ambiguous_target_app_fails_without_a_click():
    rig = FakeRig()
    assert step({"button": "b", "target_app": "Nope"}, rig).failed == 1
    assert step({"button": "b", "target_app": "Twin"}, rig).failed == 1
    assert rig.buttons == []


def test_await_timeout_fails_unless_optional():
    a = {"device": "test-pump", "attribute": "switch", "value": "on", "timeout_seconds": 1}
    assert step({"await": a}, FakeRig(attr="off")).failed == 1
    t = step({"await": dict(a, optional=True)}, FakeRig(attr="off"))
    assert (t.failed, t.warnings) == (0, 1)


def test_await_on_a_value_held_at_its_mark_needs_a_change_or_holds():
    a = {"device": "test-pump", "attribute": "switch", "value": "on", "timeout_seconds": 1}
    assert step({"await": dict(a, holds=False)}, FakeRig(attr="on")).failed == 1
    assert step({"await": dict(a, holds=True)}, FakeRig(attr="on")).failed == 0
    t = step({"await": a}, FakeRig(attr="on"))       # no holds: passes as before, with a warning
    assert (t.failed, t.warnings) == (0, 1)


def test_log_guard_sees_a_label_with_regex_characters():
    label = "Mirror Switch (test)"
    t = tally()
    h.check_log_guard({}, logs((label, "error", "boom")), label, t)
    assert t.failed == 1
    t = tally()
    h.check_log_guard({}, logs((label, "info", "fine"), ("Other app", "error", "boom")), label, t)
    assert (t.passed, t.failed) == (1, 0)


def test_log_guard_allows_the_version_notice_and_spec_patterns():
    cap = logs(("App", "warn", "New version: 1.2 (was: 1.1)"), ("App", "warn", "UI sync rejected"))
    t = tally()
    h.check_log_guard({"allow_log_patterns": ["UI sync"]}, cap, "App", t)
    assert t.failed == 0
    t = tally()
    h.check_log_guard({}, cap, "App", t)
    assert t.failed == 1
    t = tally()
    h.check_log_guard({"allow_warnings": True}, cap, "App", t)
    assert (t.passed, t.failed) == (0, 0)


def test_default_log_assertion_source_is_the_literal_label():
    label = "Mirror Switch (test)"
    case = {"assert_logs": [{"pattern": "mirrored", "level": "info"}]}
    t = tally()
    h.check_logs(case, logs((label, "info", "mirrored on")), label, t)
    assert (t.passed, t.failed) == (1, 0)
    case = {"assert_logs": [{"pattern": "mirrored", "negate": True}]}
    t = tally()
    h.check_logs(case, logs((label, "info", "mirrored on")), label, t)
    assert t.failed == 1


def test_log_assertion_source_given_as_regex_is_kept():
    case = {"assert_logs": [{"pattern": "x", "source": "^test-.*-sensor$"}]}
    t = tally()
    h.check_logs(case, logs(("test-a-sensor", "info", "x")), "App", t)
    assert t.passed == 1


def test_event_source_label_does_not_match_a_longer_label():
    rig = FakeRig()
    case = {"assert_events": [{"attribute": "switch", "value": "on", "source": "test-pump"}]}
    t = tally()
    h.check_events(case, events(("test-pump-active", 8, "switch", "on")), rig.label_to_id, t)
    assert (t.passed, t.failed) == (0, 1)
    t = tally()
    h.check_events(case, events(("test-pump", 7, "switch", "on")), rig.label_to_id, t)
    assert (t.passed, t.failed) == (1, 0)


def test_event_source_not_a_known_label_is_a_regex():
    assert h.event_source("test-.*", {"test-pump": "7"}) == "test-.*"
    assert h.event_source(None, {"test-pump": "7"}) is None
    assert h.event_source("test-pump", {"test-pump": "7"}) == 7


def test_capture_closed_early_fails():
    cap, evt = logs(), events()
    t = tally()
    h.check_captures(cap, evt, t)
    assert t.failed == 0
    cap.closed_early = True
    h.check_captures(cap, evt, t)
    assert t.failed == 1


class FakeSim(h.SimClock):
    """A SimClock against a scripted sim: a clock (ms), jobs due at given times
    (a job may schedule another, `then`: [delay ms]), and a journal."""

    def __init__(self, journal=(), idle_code=200, jobs=(), then=None):
        super().__init__("127.0.0.1:1", None, tally(), sleep=lambda s: None)
        self.calls, self.entries, self.idle_code = [], list(journal), idle_code
        self.t_ms, self.jobs, self.then, self.fired = 1_000_000, sorted(jobs), dict(then or {}), []

    def _run_due(self):
        while self.jobs and self.jobs[0] <= self.t_ms:
            at = self.jobs.pop(0)
            self.fired.append(at)
            for d in self.then.pop(at, []):
                self.jobs = sorted(self.jobs + [self.t_ms + d])

    def _json(self, path, body=None, timeout=None):
        self.calls.append((path.split("?")[0], body))
        if path.startswith("/sim/idle"):
            if self.idle_code != 200:
                return 504, {"why": "stall", "pending": []}
            self._run_due()
            return 200, {"idle": True, "seq": 9, "now": self.t_ms, "nextDue": self.jobs[0] if self.jobs else None}
        if path.startswith("/sim/clock"):
            self.t_ms += body["advanceMs"]
            return 200, {"success": True}
        if path.startswith("/sim/info"):
            return 200, {"sim": True, "seq": 5, "now": self.t_ms}
        if path.startswith("/sim/journal"):
            since = int(path.split("since=")[1].split("&")[0])
            got = [e for e in self.entries if e["seq"] > since]
            return 200, {"entries": got, "next": got[-1]["seq"] if got else since}
        raise AssertionError(path)


T0 = 1_000_000


def test_sim_passes_declared_time_jumping_job_to_job():
    # a job at +3 s schedules one 2 s later (+5 s, inside the window); one at +9 s is outside it
    sim = FakeSim(jobs=[T0 + 3000, T0 + 9000], then={T0 + 3000: [2000]})
    sim.pass_time(6)
    assert sim.fired == [T0 + 3000, T0 + 5000]
    assert [b["advanceMs"] for p, b in sim.calls if p == "/sim/clock"] == [3000, 2000, 1000]
    assert sim.t_ms == T0 + 6000
    sim.calls.clear()
    sim.pass_time(0)
    assert [p for p, _ in sim.calls] == ["/sim/idle"]


def test_sim_pass_time_with_nothing_due_is_one_jump():
    sim = FakeSim()
    sim.pass_time(14)
    assert [b["advanceMs"] for p, b in sim.calls if p == "/sim/clock"] == [14000]


def test_sim_that_never_idles_fails_the_case():
    sim = FakeSim(idle_code=504)
    sim.settle()
    assert sim.t.failed == 1


def test_await_on_a_sim_jumps_to_the_job_that_changes_the_value():
    sim = FakeSim(jobs=[T0 + 7000])

    class Rig(FakeRig):
        def current_attribute(self, label, attr):
            return "on" if sim.fired else "off"
    t = tally()
    h.run_step({"await": {"device": "test-pump", "attribute": "switch", "value": "on", "timeout_seconds": 30}},
               "action", Rig(), t, sim)
    assert t.failed == 0
    assert [b["advanceMs"] for p, b in sim.calls if p == "/sim/clock"] == [7000]


def test_await_on_a_sim_times_out_on_its_clock():
    sim, t = FakeSim(jobs=[T0 + 60000]), tally()
    h.run_step({"await": {"device": "test-pump", "attribute": "switch", "value": "on", "timeout_seconds": 2}},
               "action", FakeRig(attr="off"), t, sim)
    assert t.failed == 1
    assert sim.fired == []
    assert sim.t_ms == T0 + 2000


def test_journal_signatures_match_capture_frames():
    log = {"kind": "log", "app": 10, "msg": "a <b> & 'c'"}
    assert h.frame_matches(h.journal_signature(log), {"id": 10, "msg": "a &lt;b&gt; &amp; &apos;c&apos;"})
    assert not h.frame_matches(h.journal_signature(log), {"id": 11, "msg": "a <b> & 'c'"})
    cut = {"kind": "log", "dev": 7, "msg": "x" * 500 + "…"}
    assert h.frame_matches(h.journal_signature(cut), {"id": 7, "msg": "x" * 600})
    evt = {"kind": "event", "dev": 7, "name": "switch", "value": "on"}
    assert h.frame_matches(h.journal_signature(evt), {"deviceId": 7, "name": "switch", "value": "on"})
    assert not h.frame_matches(h.journal_signature(evt), {"deviceId": 7, "name": "switch", "value": "off"})
    loc = {"kind": "event", "dev": None, "location": True, "name": "mode", "value": "Away"}
    assert h.frame_matches(h.journal_signature(loc), {"deviceId": 0, "name": "mode", "value": "Away"})


def test_missing_frames_counts_repeats():
    e = {"kind": "event", "dev": 7, "name": "switch", "value": "on"}
    frame = {"deviceId": 7, "name": "switch", "value": "on"}
    assert h.missing_frames([e, e], [frame]) != []
    assert h.missing_frames([e, e], [frame, frame]) == []
    assert h.missing_frames([], []) == []


def test_sim_case_is_judged_only_once_the_captures_hold_the_journal():
    journal = [{"seq": 6, "kind": "log", "app": 10, "msg": "late line"}]
    sim = FakeSim(journal)
    cap = logs()
    sim.CAPTURE_GUARD_S = 0
    sim.sync_captures(5, cap, events())
    assert sim.t.failed == 1
    sim = FakeSim(journal)
    cap = logs(("SUT", "info", "late line"))
    cap._messages[0]["id"] = 10
    sim.sync_captures(5, cap, events())
    assert sim.t.failed == 0


def test_a_hub_is_never_asked_whether_it_is_a_sim():
    class Opener:
        def open(self, *a, **k):
            raise AssertionError("a hub address was asked /sim/info")
    assert isinstance(h.clock_for({"hub_ip": "192.0.2.5"}, "192.0.2.5", Opener(), tally()), h.WallClock)


# ── Cases end on facts: a fake hub on a fake clock (no wall time) ─────────

class FakeTime:
    """The hub's time as the harness sees it: sleeping moves it, and reactions
    scheduled with at() happen once it reaches them."""

    def __init__(self):
        self.t, self.sleeps, self.due = 0.0, [], []

    def now(self):
        return self.t

    def sleep(self, s):
        self.sleeps.append(s)
        self.t += s
        self.run()

    def at(self, delay, fn):
        self.due.append((self.t + delay, len(self.due), fn))
        self.run()

    def run(self):
        while True:
            ready = sorted(d for d in self.due if d[0] <= self.t)
            if not ready:
                return
            self.due.remove(ready[0])
            ready[0][2]()

    def declared(self):
        """The sleeps that are not an await's poll interval."""
        return [s for s in self.sleeps if s != 0.25]


class HubRig(FakeRig):
    """A rig whose devices hold attributes and whose app reacts to commands
    after a delay, writing events and log lines to the run's captures."""

    def __init__(self, clock_time, caps, react=None):
        super().__init__()
        self.time, self.caps, self.react = clock_time, caps, react or {}
        self.attrs, self.sent, self.jobs = {}, [], []

    def current_attribute(self, label, attr):
        return self.attrs.get((label, attr))

    def maker_send(self, device_id, command, args=None):
        label = next(k for k, v in self.label_to_id.items() if v == device_id)
        self.sent.append((label, command, self.time.now()))
        self.set(label, "switch", command)
        for delay, fn in self.react.get((label, command), []):
            self.time.at(delay, lambda fn=fn: fn(self))
        return True

    def set(self, label, attr, value):
        self.attrs[(label, attr)] = value
        self.event(label, attr, value)

    def event(self, label, attr, value):
        self.caps.evt._ingest(json.dumps({"displayName": label, "deviceId": int(self.label_to_id[label]),
                                          "name": attr, "value": value}))

    def log(self, level, msg, name="App"):
        self.caps.log._ingest(json.dumps({"name": name, "level": level, "msg": msg, "id": 10}))

    def fetch(self, path, timeout=15):
        assert path == "/installedapp/statusJson/10", path
        return {"scheduledJobs": self.jobs}


def hub(react=None, force=None):
    ft = FakeTime()
    clock = h.WallClock(sleep=ft.sleep, now=ft.now)
    clock.force = force
    caps = h.RunCaptures(LogCapture(hub_ip="192.0.2.1"), EventCapture(hub_ip="192.0.2.1"))
    return ft, clock, caps, HubRig(ft, caps, react)


def run(cases, react=None, force=None, attrs=None):
    ft, clock, caps, rig = hub(react, force)
    rig.attrs.update(attrs or {})
    t, prev = tally(), None
    for c in cases:
        prev = h.run_case(c, rig, t, "App", caps, clock, prev)
    h.close_guard(prev, caps, clock, t, "App")
    return t, ft, rig


def out(t):
    return t._out.getvalue()


def test_classify_by_the_value_at_the_mark():
    case = {"assert": [{"device": "a", "attribute": "switch", "value": "on"},
                       {"device": "b", "attribute": "switch", "value": "on"},
                       {"device": "c", "attribute": "temperature", "value": 20, "tolerance": 0.5}],
            "assert_logs": [{"pattern": "x"}, {"pattern": "y", "negate": True}],
            "assert_events": [{"attribute": "switch"}, {"attribute": "level", "negate": True}]}
    pos, neg = h.classify(case, {("a", "switch"): "off", ("b", "switch"): "on", ("c", "temperature"): "20.3"})
    assert [(k, x.get("device") or x.get("pattern") or x.get("attribute")) for k, x in pos] == \
        [("attr", "a"), ("log", "x"), ("event", "switch")]
    assert [(k, x.get("device") or x.get("pattern") or x.get("attribute")) for k, x in neg] == \
        [("attr", "b"), ("attr", "c"), ("log", "y"), ("event", "level")]


def test_positives_only_case_ends_when_they_hold():
    react = {("test-pump", "on"): [(1.0, lambda r: r.set("test-pump-active", "switch", "on"))]}
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 30,
            "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}],
            "assert_events": [{"attribute": "switch", "value": "on", "source": "test-pump-active"}]}
    t, ft, _ = run([case], react, attrs={("test-pump-active", "switch"): "off"})
    assert (t.failed, t.warnings) == (0, 0), out(t)
    assert ft.declared() == [] and 1.0 <= ft.t < 2.0, ft.t


def test_positive_that_never_holds_is_hung_at_the_guard():
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 5,
            "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}]}
    t, ft, _ = run([case], attrs={("test-pump-active", "switch"): "off"})
    assert "hung" in out(t) and t.failed == 2
    assert 60 <= ft.t < 61


def test_negative_without_a_marker_keeps_the_window_and_warns():
    react = {("test-pump", "on"): [(3.0, lambda r: r.set("test-pump-active", "switch", "on"))]}
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 5,
            "assert_events": [{"attribute": "switch", "source": "test-pump-active", "negate": True}]}
    t, ft, _ = run([case], react)
    assert ft.declared() == [5.0]
    assert t.warnings == 1 and "c: 1 negative(s) without until or timing" in out(t)
    assert t.failed == 1                # the event at 3 s fell in the 5 s window


def test_negatives_are_judged_up_to_the_marker():
    def decide(r):
        r.log("info", "decision: hold")

    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 30,
            "until": {"log": "decision: hold"},
            "assert_events": [{"attribute": "switch", "source": "test-pump-active", "negate": True}]}
    after = {("test-pump", "on"): [(1.0, decide), (1.1, lambda r: r.set("test-pump-active", "switch", "on"))]}
    t, ft, _ = run([case], after)
    assert (t.failed, t.warnings) == (0, 0), out(t)
    assert ft.declared() == [] and ft.t < 2
    before = {("test-pump", "on"): [(0.5, lambda r: r.set("test-pump-active", "switch", "on")), (1.0, decide)]}
    t, _, _ = run([case], before)
    assert t.failed == 1


def test_a_marker_never_seen_is_hung():
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 2,
            "until": {"log": "decision"}, "assert_logs": [{"pattern": "boom", "negate": True}]}
    t, ft, _ = run([case])
    assert "hung" in out(t) and t.failed == 1 and ft.t >= 60


def test_a_declared_window_is_passed_without_a_warning():
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 9,
            "timing": {"window_s": 4, "reason": "no log on a skipped retry"},
            "assert_logs": [{"pattern": "retry", "negate": True}]}
    t, ft, _ = run([case])
    assert (t.failed, t.warnings) == (0, 0) and ft.declared() == [4.0]


def test_job_marker_on_a_hub_reads_statusjson():
    def ran(r):
        r.jobs[0]["prevRunTime"] = "2026-12-20T10:00:05+0000"
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}],
            "until": {"job": "verify", "ran": True},
            "assert_logs": [{"pattern": "boom", "negate": True}]}
    ft, clock, caps, rig = hub({("test-pump", "on"): [(2.0, ran)]})
    rig.jobs = [{"handler": "verify", "schedule": "0 * * * * ?", "prevRunTime": "2026-12-20T10:00:00+0000"}]
    t = tally()
    h.run_case(case, rig, t, "App", caps, clock)
    assert (t.failed, t.warnings) == (0, 0) and 2.0 <= ft.t < 3.0


def test_one_shot_job_seen_then_gone_after_its_time_has_run():
    ft, clock, caps, rig = hub()
    ft.t = h._utc("2026-12-20T10:00:00+0000")
    rig.jobs = [{"handler": "verify", "schedule": "Once", "nextRunTime": "2026-12-20T10:00:03+0000"}]
    w = h.JobWatch(rig, clock, 10, "verify")
    rig.jobs = []
    assert not w.ran()                  # gone before its time: cancelled, not run
    rig.jobs = [{"handler": "verify", "schedule": "Once", "nextRunTime": "2026-12-20T10:00:03+0000"}]
    w = h.JobWatch(rig, clock, 10, "verify")
    ft.t += 4
    rig.jobs = []
    assert w.ran()


def test_setup_wait_is_not_capped_and_setup_ending_on_an_await_has_none():
    case = {"name": "c", "setup": [{"device": "test-pump", "command": "off"}], "setup_wait_seconds": 12,
            "actions": [{"device": "test-pump", "command": "on"}],
            "assert": [{"device": "test-pump", "attribute": "switch", "value": "on"}]}
    t, ft, _ = run([case])
    assert ft.declared() == [12.0] and t.failed == 0
    case = {"name": "c", "setup": [{"device": "test-pump", "command": "off"},
                                   {"await": {"device": "test-pump", "attribute": "switch", "value": "off"}}],
            "actions": [{"device": "test-pump", "command": "on"}],
            "assert": [{"device": "test-pump", "attribute": "switch", "value": "on"}]}
    t, ft, _ = run([case], attrs={("test-pump", "switch"): "on"})
    assert ft.declared() == [] and t.failed == 0, out(t)


def test_await_counts_from_the_mark_before_the_step_it_follows():
    # the event comes with the command, before the await starts; it still counts
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"},
                                     {"await": {"event": {"attribute": "switch", "value": "on", "source": "test-pump"}}}],
            "assert": [{"device": "test-pump", "attribute": "switch", "value": "on"}]}
    t, ft, _ = run([case], attrs={("test-pump", "switch"): "off"})
    assert t.failed == 0 and ft.t < 1, out(t)
    # a value held at the mark with no event since is a hang, unless holds: true
    steps = [{"await": {"device": "test-pump", "attribute": "switch", "value": "on", "timeout_seconds": 5,
                        "holds": False}}]
    ft, clock, caps, rig = hub()
    rig.attrs[("test-pump", "switch")] = "on"
    t = tally()
    h.run_steps(steps, "setup", rig, t, clock, caps)
    assert t.failed == 1 and "held at the mark" in out(t)
    steps[0]["await"]["holds"] = True
    t = tally()
    h.run_steps(steps, "setup", rig, t, clock, caps)
    assert t.failed == 0


def test_await_log_and_job_forms():
    react = {("test-pump", "on"): [(2.0, lambda r: r.log("info", "cycle started"))]}
    ft, clock, caps, rig = hub(react)
    t = tally()
    h.run_steps([{"device": "test-pump", "command": "on"},
                 {"await": {"log": {"pattern": "cycle started"}}}], "action", rig, t, clock, caps, app_label="App")
    assert t.failed == 0 and 2.0 <= ft.t < 3.0, out(t)
    t = tally()
    h.run_steps([{"await": {"log": {"pattern": "never"}, "timeout_seconds": 3}}], "action", rig, t, clock, caps,
                app_label="App")
    assert t.failed == 1 and "hung" in out(t)


def test_fast_passes_declared_waits_as_zero():
    case = {"name": "c", "setup": [{"device": "test-pump", "command": "off"}], "setup_wait_seconds": 4,
            "command_spacing_seconds": 2,
            "actions": [{"device": "test-pump", "command": "on"}, {"device": "test-pump", "command": "off"}],
            "wait_seconds": 5, "assert_logs": [{"pattern": "x", "negate": True}]}
    t, ft, _ = run([case], force=("fast", 0.0))
    assert ft.declared() == [0, 0, 0] and ft.t == 0


def test_late_passes_time_before_each_step():
    case = {"name": "c", "setup": [{"device": "test-pump", "command": "off"}],
            "actions": [{"device": "test-pump", "command": "on"}],
            "assert": [{"device": "test-pump", "attribute": "switch", "value": "on"}]}
    t, ft, rig = run([case], force=("late", 3.0))
    assert [at for _, _, at in rig.sent] == [3.0, 7.0]      # 3 s, the 1 s setup wait, 3 s
    assert t.failed == 0


def test_a_race_shows_as_different_verdicts_in_fast_and_late():
    # the app turns the pump off 2 s after it is turned on; the case judges "stays on" after 5 s
    react = {("test-pump", "on"): [(2.0, lambda r: r.set("test-pump", "switch", "off"))]}
    case = {"name": "c", "setup": [{"device": "test-pump", "command": "on"}],
            "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 5,
            "assert": [{"device": "test-pump", "attribute": "switch", "value": "on"}]}
    fast, _, _ = run([case], react, force=("fast", 0.0))
    late, _, _ = run([case], react, force=("late", 3.0))
    assert fast.failed == 0 and late.failed == 1


def test_parse_force():
    assert h.parse_force(None) is None and h.parse_force("") is None
    assert h.parse_force("fast") == ("fast", 0.0)
    assert h.parse_force("late:3") == ("late", 3.0)
    try:
        h.parse_force("slow")
    except SystemExit:
        pass
    else:
        raise AssertionError("BEHAVIOR_FORCE=slow accepted")


def test_late_warn_fails_the_case_that_caused_it():
    # c1's warn comes 3 s after its positive held, during c2's setup
    react = {("test-pump", "on"): [(0.5, lambda r: r.set("test-pump-active", "switch", "on")),
                                   (1.6, lambda r: r.log("warn", "late trouble"))]}
    c1 = {"name": "c1", "actions": [{"device": "test-pump", "command": "on"}],
          "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}]}
    c2 = {"name": "c2", "setup": [{"device": "test-pump-active", "command": "off"}], "setup_wait_seconds": 2,
          "actions": [{"device": "test-pump-active", "command": "on"}],
          "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}]}
    t, ft, _ = run([c1, c2], react, attrs={("test-pump-active", "switch"): "off"})
    text = out(t)
    assert t.failed == 1 and "unexpected warn from App: 'late trouble' [case c1]" in text, text
    assert "no unexpected warn/error from App [case c2]" in text


def test_a_setup_line_the_next_case_allows_is_its_own():
    # c2's setup saves settings, which logs a warn c2 allows; c1 does not allow it
    react = {("test-pump", "on"): [(0.1, lambda r: r.set("test-pump-active", "switch", "on"))],
             ("test-pump-active", "off"): [(0.1, lambda r: r.log("warn", "UI sync failed"))]}
    c1 = {"name": "c1", "actions": [{"device": "test-pump", "command": "on"}],
          "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}]}
    c2 = {"name": "c2", "setup": [{"device": "test-pump-active", "command": "off"}],
          "actions": [{"device": "test-pump-active", "command": "on"}],
          "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}],
          "allow_log_patterns": ["UI sync failed"]}
    t, _, _ = run([c1, c2], react, attrs={("test-pump-active", "switch"): "off"})
    assert t.failed == 0, out(t)
    t, _, _ = run([c1, dict(c2, allow_log_patterns=[])], react, attrs={("test-pump-active", "switch"): "off"})
    assert t.failed == 1 and "'UI sync failed' [case c1]" in out(t)


def test_guard_window_ends_at_the_next_mark():
    react = {("test-pump", "on"): [(0.1, lambda r: r.set("test-pump-active", "switch", "on"))],
             ("test-pump-active", "on"): [(0.1, lambda r: r.log("warn", "c2 trouble"))]}
    c1 = {"name": "c1", "actions": [{"device": "test-pump", "command": "on"}],
          "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}]}
    c2 = {"name": "c2", "setup": [{"device": "test-pump-active", "command": "off"}],
          "actions": [{"device": "test-pump-active", "command": "on"}],
          "assert_logs": [{"pattern": "c2 trouble"}]}
    t, _, _ = run([c1, c2], react, attrs={("test-pump-active", "switch"): "off"})
    text = out(t)
    assert "no unexpected warn/error from App [case c1]" in text
    assert "unexpected warn from App: 'c2 trouble' [case c2]" in text, text


def test_closed_capture_fails_the_case_and_its_guard():
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}],
            "assert": [{"device": "test-pump", "attribute": "switch", "value": "on"}]}
    ft, clock, caps, rig = hub()
    caps.log.closed_early = True
    t = tally()
    prev = h.run_case(case, rig, t, "App", caps, clock)
    h.close_guard(prev, caps, clock, t, "App")
    assert t.failed == 2


def test_window_positions_survive_trimming():
    cap = LogCapture(hub_ip="192.0.2.1", max_messages=3)
    for i in range(5):
        cap._ingest(json.dumps({"name": "App", "level": "info", "msg": f"m{i}", "id": 10}))
    assert cap.received == 5
    assert [m["msg"] for m in cap.window(3).messages] == ["m3", "m4"]
    assert [m["msg"] for m in cap.window(0, 3).messages] == ["m2"]
    assert h.Window(cap, 2).first_at(pattern="m4") == 4
    evt = EventCapture(hub_ip="192.0.2.1", max_events=2)
    for i in range(4):
        evt._ingest(json.dumps({"deviceId": 7, "name": "switch", "value": str(i)}))
    assert evt.received == 4 and [e["value"] for e in evt.window(3).events] == ["3"]


def test_job_await_on_a_sim_reads_exec_end():
    sim = FakeSim([{"seq": 6, "kind": "exec.end", "app": 10, "method": "other"},
                   {"seq": 7, "kind": "exec.end", "app": 10, "method": "verify"}])
    t = tally()
    h.run_step({"await": {"job": "verify", "ran": True}}, "action", FakeRig(), t, sim)
    assert t.failed == 0, t._out.getvalue()
    assert any(p == "/sim/journal" for p, _ in sim.calls)
    sim = FakeSim([{"seq": 6, "kind": "exec.end", "app": 10, "method": "other"}])
    t = tally()
    h.run_step({"await": {"job": "verify", "ran": True, "timeout_seconds": 5}}, "action", FakeRig(), t, sim)
    assert t.failed == 1


if __name__ == "__main__":
    passed = failed = 0
    for name, fn in sorted((n, f) for n, f in globals().items() if n.startswith("test_") and callable(f)):
        try:
            fn()
            print(f"[PASS] {name}")
            passed += 1
        except AssertionError as exc:
            print(f"[FAIL] {name}: {exc}")
            failed += 1
        except Exception as exc:
            print(f"[FAIL] {name}: {type(exc).__name__}: {exc}")
            failed += 1
    print(f"\n{passed} passed, {failed} failed")
    sys.exit(1 if failed else 0)


# ── within_s / not_before_s: a case whose timing is the behaviour ─────────

def _timed(delay, **bounds):
    react = {("test-pump", "on"): [(delay, lambda r: r.set("test-pump-active", "switch", "on"))]}
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "wait_seconds": 1,
            "assert": [{"device": "test-pump-active", "attribute": "switch", "value": "on"}], **bounds}
    return run([case], react, attrs={("test-pump-active", "switch"): "off"})


def test_within_passes_when_positives_hold_in_time():
    t, _, _ = _timed(1.0, within_s=1.5)
    assert (t.failed, t.warnings) == (0, 0), out(t)
    assert "positives held after" in out(t)


def test_within_fails_a_positive_that_holds_late():
    t, ft, _ = _timed(2.0, within_s=1.5)
    assert t.failed == 1 and "later than within_s 1.5" in out(t), out(t)
    assert ft.t < 3                     # it still ends on the fact, not at the guard


def test_without_bounds_a_late_positive_still_passes():
    t, _, _ = _timed(2.0)
    assert t.failed == 0, out(t)


def test_not_before_fails_a_positive_that_holds_early():
    t, _, _ = _timed(1.0, not_before_s=1.8)
    assert t.failed == 1 and "earlier than not_before_s 1.8" in out(t), out(t)
    t, _, _ = _timed(2.0, not_before_s=1.8, within_s=2.5)
    assert t.failed == 0, out(t)


def test_bounds_need_a_positive_and_no_slept_window():
    case = {"name": "c", "actions": [{"device": "test-pump", "command": "on"}], "within_s": 1,
            "timing": {"window_s": 1, "reason": "r"},
            "assert_logs": [{"pattern": "x", "negate": True}]}
    t, _, _ = run([case])
    assert "need a positive to time" in out(t)


def test_a_long_within_raises_the_hang_guard():
    t, ft, _ = _timed(70.0, within_s=80)
    assert t.failed == 0, out(t)
