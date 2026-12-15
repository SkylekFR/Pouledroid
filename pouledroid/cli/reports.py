"""Rendering test plan reports (the JSON dict returned by run_test_plan)."""

from __future__ import annotations

from pathlib import Path
from xml.sax.saxutils import escape, quoteattr


def console(rep: dict) -> str:
    lines = []
    for r in rep["results"]:
        status = "PASS" if r["ok"] else ("FAIL" if r["failed_step"] else "ERROR")
        lines.append(f"{status} {r['journey']:<30} {r['seconds']:>6.1f}s  {r['serial']}")
    passed = sum(r["ok"] for r in rep["results"])
    lines.append(f"{passed}/{len(rep['results'])} passed in {rep['seconds']:.1f}s on {rep['devices']} device(s)")
    lines += ["\n" + r["details"] for r in rep["results"] if not r["ok"]]
    return "\n".join(lines)


def junit(rep: dict) -> str:
    cases = []
    for r in rep["results"]:
        body = "" if r["ok"] else f"<failure message={quoteattr(r['error'][:500])}>{escape(r['details'])}</failure>"
        cases.append(f'  <testcase classname="pouledroid.journeys" name={quoteattr(r["journey"])} '
                     f'time="{r["seconds"]}">{body}</testcase>')
    fails = sum(not r["ok"] for r in rep["results"])
    return ('<?xml version="1.0" encoding="UTF-8"?>\n'
            f'<testsuite name="pouledroid" tests="{len(rep["results"])}" failures="{fails}" time="{rep["seconds"]}">\n'
            + "\n".join(cases) + "\n</testsuite>\n")


def write_junit(path: Path, rep: dict) -> None:
    path.write_text(junit(rep), encoding="utf-8")
