#!/usr/bin/env python3
# Copyright (c) 2026 PJ
# SPDX-License-Identifier: MIT
"""Check the rule lines in ARCHITECTURE.md and generate ARCHITECTURE_CHECKLIST.md.

A rule line closes the text of a rule:

    *Rule:* `must-run-misfire` · MUST · apps, drivers · review
    *Rule:* `intdiv` · MUST · apps, drivers · review — Divide integers with `.intdiv()`

The text after the dash is the rule's line in the checklist. Without it, the
checklist uses the bold lead or the first sentence of the rule's text.

Checks:
  - every rule line is well formed: a dash-case id, a level (MUST, SHOULD, MAY),
    what it applies to (apps, drivers), and how it is checked (lint, test, review);
  - no id appears twice;
  - every `arch:ok <id>: <reason>` marker in a Groovy source names a known rule
    and gives a reason;
  - ARCHITECTURE_CHECKLIST.md matches what the rule lines generate.

    scripts/check-arch-rules.py            # check; exit 1 on any problem
    scripts/check-arch-rules.py --write    # rewrite ARCHITECTURE_CHECKLIST.md
    scripts/check-arch-rules.py --stats    # count rules by level and check
"""
from __future__ import annotations

import argparse
import re
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
GUIDE = "ARCHITECTURE.md"
CHECKLIST = "ARCHITECTURE_CHECKLIST.md"
SOURCE_DIRS = ("apps", "drivers", "integrations")

LEVELS = ("MUST", "SHOULD", "MAY")
SCOPES = ("apps", "drivers")
CHECKS = ("lint", "test", "review")

RULE_START = re.compile(r"^\s*\*Rule:\*")
RULE_LINE = re.compile(r"^\s*\*Rule:\* `([^`]*)` · ([^·]+?) · ([^·]+?) · ([a-z]+)(?: — (.+?))?\\?$")
RULE_ID = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")
HEADING = re.compile(r"^(#{2,3}) +(.*)$")
ITEM = re.compile(r"^\s*(?:[-*]|\d+\.)\s+")
MARKER = re.compile(r"arch:ok\b[ \t]*([^\s:]*)[ \t]*(:?)[ \t]*(.*)")
STATEMENT_MAX = 150


class Rule:
    def __init__(self, rule_id, level, scope, check, line_no, section, anchor, statement):
        self.id, self.level, self.scope, self.check = rule_id, level, scope, check
        self.line_no, self.section, self.anchor, self.statement = line_no, section, anchor, statement


def slug(heading: str) -> str:
    """GitHub's anchor for a heading."""
    text = heading.strip().lower().replace("`", "").replace("*", "")
    return re.sub(r"[^\w\- ]", "", text).replace(" ", "-")


def plain(text: str) -> str:
    """Markdown text without links, emphasis or a trailing hard break."""
    text = re.sub(r"\[([^\]]*)\]\([^)]*\)", r"\1", text)
    text = text.replace("**", "").rstrip("\\").strip()
    return re.sub(r"\s+", " ", text)


def statement_of(block: list[str]) -> str:
    """One line that says what a rule's text asks: its bold lead, or its first sentence."""
    text = " ".join(line.strip() for line in block)
    text = ITEM.sub("", text, count=1)
    lead = re.match(r"\*\*(.+?)\*\*", text)
    if lead:
        out = plain(lead.group(1))
    else:
        out = plain(text)
        end = re.search(r"[.:](?= |$)", out)
        if end:
            out = out[:end.start()]
    out = out.rstrip(".:, ")
    if len(out) > STATEMENT_MAX:
        out = out[:STATEMENT_MAX].rsplit(" ", 1)[0] + "…"
    return out


def parse_guide(text: str):
    """Return (rules, problems) for the guide's text."""
    lines = text.split("\n")
    rules, problems = [], []
    h2 = h3 = ""
    anchor = ""
    in_code = False
    for n, line in enumerate(lines):
        if line.lstrip().startswith("```"):
            in_code = not in_code
            continue
        if in_code:
            continue
        head = HEADING.match(line)
        if head:
            if head.group(1) == "##":
                h2, h3 = head.group(2).strip(), ""
            else:
                h3 = head.group(2).strip()
            anchor = slug(head.group(2))
            continue
        if not RULE_START.match(line):
            continue
        m = RULE_LINE.match(line)
        if not m:
            problems.append(f"{GUIDE}:{n + 1}: malformed rule line")
            continue
        rule_id, level, scope, check = (g.strip() for g in m.groups()[:4])
        said = (m.group(5) or "").strip()
        where = f"{GUIDE}:{n + 1}: `{rule_id}`"
        if not RULE_ID.fullmatch(rule_id):
            problems.append(f"{where}: the id is not dash-case")
        if level not in LEVELS:
            problems.append(f"{where}: level '{level}' is not one of {', '.join(LEVELS)}")
        scopes = [s.strip() for s in scope.split(",")]
        if not scopes or any(s not in SCOPES for s in scopes):
            problems.append(f"{where}: applies to '{scope}', expected {' and/or '.join(SCOPES)}")
        if check not in CHECKS:
            problems.append(f"{where}: checked by '{check}', expected one of {', '.join(CHECKS)}")
        # The rule's text is the block that ends just above its rule line(s).
        top = n
        while top > 0 and RULE_START.match(lines[top - 1]):
            top -= 1
        start = top
        while start > 0 and lines[start - 1].strip() and not ITEM.match(lines[start]):
            start -= 1
        block = lines[start:top] if top > start else [rule_id]
        section = f"{h2}: {h3}" if h3 else h2
        rules.append(Rule(rule_id, level, ", ".join(scopes), check, n + 1, section, anchor,
                          said or statement_of(block)))
    seen = Counter(r.id for r in rules)
    for rule_id, count in sorted(seen.items()):
        if count > 1:
            where = ", ".join(str(r.line_no) for r in rules if r.id == rule_id)
            problems.append(f"{GUIDE}: `{rule_id}` is used {count} times (lines {where})")
    return rules, problems


def render_checklist(rules) -> str:
    out = [
        "<!--",
        "Copyright (c) 2026 PJ",
        "SPDX-License-Identifier: MIT",
        "-->",
        "",
        "# Architecture checklist",
        "",
        f"Every rule in [`{GUIDE}`]({GUIDE}), one line each: its id, its level, what it applies to and how",
        "it is checked. The link goes to the section that explains it. Generated by",
        "`scripts/check-arch-rules.py --write`; edit the guide, not this file.",
        "",
        f"{len(rules)} rules: " + ", ".join(
            f"{sum(1 for r in rules if r.level == lv)} {lv}" for lv in LEVELS) + ".",
    ]
    section = None
    for r in rules:
        if r.section != section:
            section = r.section
            out += ["", f"## {section}", ""]
        out.append(f"- `{r.id}` · {r.level} · {r.scope} · {r.check}: [{r.statement}]({GUIDE}#{r.anchor})")
    return "\n".join(out) + "\n"


def marker_problems(root: Path, known: set[str]) -> list[str]:
    problems = []
    for top in SOURCE_DIRS:
        base = root / top
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*.groovy")):
            try:
                text = path.read_text(encoding="utf-8", errors="replace")
            except OSError:
                continue
            if "arch:ok" not in text:
                continue
            for n, line in enumerate(text.split("\n"), 1):
                m = MARKER.search(line)
                if not m:
                    continue
                where = f"{path.relative_to(root)}:{n}"
                rule_id, colon, reason = m.group(1), m.group(2), m.group(3).strip()
                if rule_id not in known:
                    problems.append(f"{where}: arch:ok names an unknown rule '{rule_id}'")
                elif not colon or not reason:
                    problems.append(f"{where}: arch:ok {rule_id} gives no reason (arch:ok {rule_id}: <reason>)")
    return problems


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--write", action="store_true", help=f"rewrite {CHECKLIST}")
    ap.add_argument("--stats", action="store_true", help="count rules by level and by check")
    ap.add_argument("--root", type=Path, default=ROOT, help="repository root (default: this script's)")
    args = ap.parse_args(argv)

    guide = args.root / GUIDE
    if not guide.is_file():
        print(f"{GUIDE} not found under {args.root}", file=sys.stderr)
        return 1
    rules, problems = parse_guide(guide.read_text(encoding="utf-8"))
    problems += marker_problems(args.root, {r.id for r in rules})

    if args.stats:
        for key in ("level", "check", "scope"):
            counts = Counter(getattr(r, key) for r in rules)
            print(f"{key}: " + ", ".join(f"{v} {k}" for k, v in counts.most_common()))

    wanted = render_checklist(rules)
    target = args.root / CHECKLIST
    if args.write:
        if not problems:
            target.write_text(wanted, encoding="utf-8")
            print(f"wrote {CHECKLIST}: {len(rules)} rules")
    elif not target.is_file() or target.read_text(encoding="utf-8") != wanted:
        problems.append(f"{CHECKLIST} is out of date: run scripts/check-arch-rules.py --write")

    for p in problems:
        print(p)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
