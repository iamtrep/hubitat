# Copyright (c) 2026 PJ
# SPDX-License-Identifier: MIT

"""Offline tests for scripts/check-arch-rules.py: rule lines, markers and the checklist."""
import importlib.util
import os
import tempfile
from pathlib import Path

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("check_arch_rules",
                                               os.path.join(HERE, "..", "check-arch-rules.py"))
car = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(car)

GUIDE = """# Guide

## Common

### Timers

- **A one-shot that must run passes `misfire`.** Text about it.\\
  *Rule:* `must-run-misfire` · MUST · apps, drivers · review

Divide with care. More text.\\
*Rule:* `intdiv` · SHOULD · apps · lint — Divide integers with `.intdiv()`
"""


def parse(text):
    return car.parse_guide(text)


def run_main(guide, sources=None, checklist=None):
    """Exit code and nothing else: main() against a temporary repository."""
    with tempfile.TemporaryDirectory() as d:
        root = Path(d)
        (root / car.GUIDE).write_text(guide, encoding="utf-8")
        for rel, text in (sources or {}).items():
            path = root / rel
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(text, encoding="utf-8")
        if checklist is None:
            assert car.main(["--root", d, "--write"]) in (0, 1)
        else:
            (root / car.CHECKLIST).write_text(checklist, encoding="utf-8")
        return car.main(["--root", d])


def test_rule_lines_are_read():
    rules, problems = parse(GUIDE)
    assert problems == []
    assert [(r.id, r.level, r.scope, r.check) for r in rules] == [
        ("must-run-misfire", "MUST", "apps, drivers", "review"),
        ("intdiv", "SHOULD", "apps", "lint"),
    ]


def test_statement_is_the_bold_lead_or_the_given_text():
    rules, _ = parse(GUIDE)
    assert rules[0].statement == "A one-shot that must run passes `misfire`"
    assert rules[1].statement == "Divide integers with `.intdiv()`"


def test_statement_falls_back_to_the_first_sentence():
    rules, _ = parse("## S\n\nKeep handlers short. Really.\\\n*Rule:* `short` · MUST · apps · review\n")
    assert rules[0].statement == "Keep handlers short"


def test_section_and_anchor_come_from_the_nearest_heading():
    rules, _ = parse(GUIDE)
    assert rules[0].section == "Common: Timers"
    assert rules[0].anchor == "timers"


def test_two_rules_on_one_text_share_its_statement():
    text = ("## S\n\n- **Write the whole value back.** More.\\\n"
            "  *Rule:* `a-one` · MUST · apps · review\\\n"
            "  *Rule:* `a-two` · MUST · apps · review\n")
    rules, problems = parse(text)
    assert problems == []
    assert [r.statement for r in rules] == ["Write the whole value back"] * 2


def test_unknown_level_is_reported():
    _, problems = parse("## S\n\nText.\\\n*Rule:* `x` · OUGHT · apps · review\n")
    assert len(problems) == 1 and "level 'OUGHT'" in problems[0]


def test_unknown_scope_and_check_are_reported():
    _, problems = parse("## S\n\nText.\\\n*Rule:* `x` · MUST · hubs · eyeball\n")
    assert len(problems) == 2


def test_id_must_be_dash_case():
    _, problems = parse("## S\n\nText.\\\n*Rule:* `Bad_Id` · MUST · apps · review\n")
    assert len(problems) == 1 and "dash-case" in problems[0]


def test_malformed_rule_line_is_reported():
    _, problems = parse("## S\n\nText.\\\n*Rule:* `x` MUST apps review\n")
    assert len(problems) == 1 and "malformed" in problems[0]


def test_duplicate_id_is_reported():
    text = ("## S\n\nOne.\\\n*Rule:* `same` · MUST · apps · review\n\n"
            "Two.\\\n*Rule:* `same` · MUST · apps · review\n")
    _, problems = parse(text)
    assert len(problems) == 1 and "used 2 times" in problems[0]


def test_rule_line_in_a_code_block_is_ignored():
    rules, problems = parse("## S\n\n```\n*Rule:* `x` · MUST · apps · review\n```\n")
    assert rules == [] and problems == []


def test_generated_checklist_passes():
    assert run_main(GUIDE) == 0


def test_stale_checklist_fails():
    assert run_main(GUIDE, checklist="old\n") == 1


def test_marker_with_known_rule_and_reason_passes():
    src = 'runIn(5, "x")   // arch:ok must-run-misfire: the next event recomputes it\n'
    assert run_main(GUIDE, {"apps/A.groovy": src}) == 0


def test_marker_with_unknown_rule_fails():
    assert run_main(GUIDE, {"apps/A.groovy": "// arch:ok no-such-rule: because\n"}) == 1


def test_marker_without_reason_fails():
    assert run_main(GUIDE, {"drivers/D.groovy": "// arch:ok intdiv\n"}) == 1
    assert run_main(GUIDE, {"drivers/D.groovy": "// arch:ok intdiv:\n"}) == 1


def test_checklist_lists_each_rule_with_a_link():
    rules, _ = parse(GUIDE)
    text = car.render_checklist(rules)
    assert "- `intdiv` · SHOULD · apps · lint: [Divide integers with `.intdiv()`](ARCHITECTURE.md#timers)" in text
    assert "2 rules: 1 MUST, 1 SHOULD, 0 MAY." in text
