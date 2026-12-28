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


class MovedClock(h._Forced):
    """A clock that moves the target's time instead of sleeping: jobs due at
    given times fire as the clock passes them, and the clock says which
    handlers ran."""

    moves_time = True

    def __init__(self, jobs=(), ran=()):
        self.t, self.jobs, self.fired, self.ran, self.synced = 1000.0, sorted(jobs), [], set(ran), []

    def now(self):
        return self.t

    def _to(self, end):
        while self.jobs and self.jobs[0] <= end:
            self.t = self.jobs.pop(0)
            self.fired.append(self.t)
        self.t = end

    def pass_time(self, seconds):
        self._to(self.t + float(seconds))

    def wait_change(self, limit):
        self._to(min([self.t + limit] + self.jobs[:1]))

    def settle(self):
        return {}

    def mark(self):
        return 5

    def sync_captures(self, mark, cap, evt_cap):
        self.synced.append(mark)

    def handler_ran(self, mark, app_id, handler):
        return (app_id, handler) in self.ran


def test_await_on_a_moved_clock_jumps_to_the_job_that_changes_the_value():
    clock = MovedClock(jobs=[1007.0])

    class Rig(FakeRig):
        def current_attribute(self, label, attr):
            return "on" if clock.fired else "off"
    t = tally()
    h.run_step({"await": {"device": "test-pump", "attribute": "switch", "value": "on", "timeout_seconds": 30}},
               "action", Rig(), t, clock)
    assert t.failed == 0
    assert clock.t == 1007.0


def test_await_on_a_moved_clock_times_out_on_that_clock():
    clock, t = MovedClock(jobs=[1060.0]), tally()
    h.run_step({"await": {"device": "test-pump", "attribute": "switch", "value": "on", "timeout_seconds": 2}},
               "action", FakeRig(attr="off"), t, clock)
    assert t.failed == 1
    assert clock.fired == [] and clock.t == 1002.0


def test_job_await_asks_a_clock_that_can_say():
    t = tally()
    h.run_step({"await": {"job": "verify", "ran": True}}, "action", FakeRig(), t, MovedClock(ran={(10, "verify")}))
    assert t.failed == 0, t._out.getvalue()
    t = tally()
    h.run_step({"await": {"job": "verify", "ran": True, "timeout_seconds": 5}}, "action", FakeRig(), t,
               MovedClock(ran={(10, "other")}))
    assert t.failed == 1


def test_without_an_extension_the_clock_sleeps():
    old = os.environ.pop("BEHAVIOR_EXTENSION", None)
    try:
        assert isinstance(h.clock_for({"hub_ip": "192.0.2.5"}, "192.0.2.5", None, tally()), h.WallClock)
    finally:
        if old is not None:
            os.environ["BEHAVIOR_EXTENSION"] = old


def test_an_extension_gives_the_clock_or_leaves_it_to_the_harness():
    import tempfile
    old = os.environ.get("BEHAVIOR_EXTENSION")
    with tempfile.TemporaryDirectory() as d:
        path = os.path.join(d, "ext.py")
        with open(path, "w") as f:
            f.write("import behavior_harness as bh\n"
                    "class Mine(bh.WallClock):\n    pass\n"
                    "def clock_for(hub, hub_ip, opener, t):\n"
                    "    return Mine() if hub.get('mine') else None\n")
        os.environ["BEHAVIOR_EXTENSION"] = path
        try:
            mine = h.clock_for({"mine": True}, "192.0.2.5", None, tally())
            assert type(mine).__name__ == "Mine" and isinstance(mine, h.WallClock)
            assert type(h.clock_for({}, "192.0.2.5", None, tally())) is h.WallClock
        finally:
            if old is None:
                del os.environ["BEHAVIOR_EXTENSION"]
            else:
                os.environ["BEHAVIOR_EXTENSION"] = old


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
