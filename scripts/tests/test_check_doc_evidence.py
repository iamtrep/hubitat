# Copyright (c) 2026 PJ
# SPDX-License-Identifier: MIT

"""Offline tests for scripts/check-doc-evidence.py: the line cap and the index files."""
import importlib.util
import os
import sys
import tempfile
from collections import Counter
from pathlib import Path

HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location("check_doc_evidence",
                                               os.path.join(HERE, "..", "check-doc-evidence.py"))
cde = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(cde)

HEAD = "# T\n\nIntro.\n\n## Section\n\n"


def run(text, name="hubitat-test.md"):
    with tempfile.TemporaryDirectory() as d:
        p = Path(d) / name
        p.write_text(text, encoding="utf-8")
        return cde.check_file(p, Counter())


def test_short_marked_bullet_passes():
    assert run(HEAD + "- A fact *(probed 2.5.2.135)*.\n") == []


def test_long_line_is_reported_with_its_line_number():
    errors = run(HEAD + "- " + "x" * cde.LINE_CAP + " *(probed 2.5.2.135)*.\n")
    assert len(errors) == 1, errors
    assert ":7: line is" in errors[0] and "cap" in errors[0], errors


def test_link_urls_do_not_count():
    url = "https://community.hubitat.com/t/" + "1" * cde.LINE_CAP
    assert run(HEAD + f"- A fact *(staff: [gopher.ny]({url}))*.\n") == []


def test_code_blocks_are_not_capped():
    assert run(HEAD + "```\n" + "y" * (cde.LINE_CAP + 50) + "\n```\n") == []


def test_tables_are_capped():
    row = "| a | " + "z" * cde.LINE_CAP + " |"
    errors = run(HEAD + "| h | n |\n|---|---|\n" + row + "\n\nMarked *(probed 2.5.2.135)*.\n")
    assert any("line is" in e for e in errors), errors


def test_index_files_skip_marks_but_keep_the_cap():
    assert run(HEAD + "- A link with no mark.\n", name="hubitat-platform-notes.md") == []
    errors = run(HEAD + "- " + "x" * (cde.LINE_CAP + 1) + "\n", name="hubitat-internal-apis.md")
    assert len(errors) == 1 and "line is" in errors[0], errors


def test_unmarked_bullet_still_fails():
    errors = run(HEAD + "- A fact with no mark.\n")
    assert errors and "no evidence mark" in errors[0], errors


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
    print(f"\n{passed} passed, {failed} failed")
    sys.exit(1 if failed else 0)
