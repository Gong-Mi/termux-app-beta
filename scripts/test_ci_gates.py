#!/usr/bin/env python3
"""Regression tests for the CI vacuous-green guards.

Covers the workflow scripts that decide whether CI is green:

- perf_check_thresholds.py / perf_extract_timing.py: a tracked benchmark
  that is missing from the timing evidence must fail, not warn. A renamed
  or deleted benchmark method leaves Gradle green because perf.yml filters
  by class, and the slowest-N window drops fast benchmarks.
- verify_tests.py and the ci.yml roster it is invoked with: every module
  that has a src/test source set must report tests.

Negative controls run the real scripts as subprocesses on synthetic JUnit
XML and timing files. They prove the gate's control flow, not CI itself.
"""
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

REPO = Path(__file__).resolve().parents[1]
WORKFLOWS = REPO / ".github" / "workflows"
sys.path.insert(0, str(WORKFLOWS))

from perf_check_thresholds import (  # noqa: E402
    BUDGETS, LINE_RE, TRACKED_BENCHMARKS, UNBUDGETED, evaluate)

PERF_CLASS = "com.termux.terminal.PerfBenchmarkTest"
REPORT_DIR = Path("terminal-emulator") / "build" / "test-results" / "testDebugUnitTest"


def run_script(name, *args, cwd):
    return subprocess.run(
        [sys.executable, str(WORKFLOWS / name), *args],
        cwd=str(cwd), capture_output=True, text=True)


def timing_line(name, seconds):
    """One line in the format perf_extract_timing.py writes."""
    return f"  {PERF_CLASS}.{name:55s} {seconds:8.3f}s"


def junit_xml(class_name, cases):
    """cases: list of (name, seconds, failed)."""
    body = "".join(
        f'<testcase name="{name}" classname="{class_name}" time="{seconds}">'
        + ('<failure message="boom"/>' if failed else "")
        + "</testcase>"
        for name, seconds, failed in cases)
    failed = sum(1 for _, _, f in cases if f)
    return (f'<testsuite name="{class_name}" tests="{len(cases)}" skipped="0" '
            f'failures="{failed}" errors="0">{body}</testsuite>')


def write_report(root, module, class_name, cases, variant="testDebugUnitTest"):
    path = root / module / "build" / "test-results" / variant / f"TEST-{class_name}.xml"
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(junit_xml(class_name, cases))
    return path


class PerfBudgetGateTest(unittest.TestCase):
    def check(self, lines):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "timing.txt"
            path.write_text("\n".join(lines) + "\n")
            return run_script("perf_check_thresholds.py", str(path), cwd=tmp)

    def test_fixture_lines_match_the_real_timing_format(self):
        self.assertEqual(len(TRACKED_BENCHMARKS), 9)
        self.assertEqual(len(BUDGETS), 9)
        self.assertLessEqual(BUDGETS.keys(), TRACKED_BENCHMARKS)
        for name in TRACKED_BENCHMARKS:
            self.assertRegex(timing_line(name, 0.5), LINE_RE.pattern, name)

    def test_all_tracked_under_budget_passes(self):
        result = self.check([timing_line(name, 0.01) for name in TRACKED_BENCHMARKS])
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("PERF-OK", result.stdout)
        self.assertNotIn("PERF-REGRESSION", result.stderr)

    def test_tracked_benchmark_without_a_budget_is_info_only(self):
        # Every tracked benchmark has a budget today, so the INFO branch is
        # exercised through evaluate() with a synthetic pair, not the CLI.
        report, failed, missing = evaluate(
            {"testPerfTruecolorSgrBurst": 100.0, "testPerfAsciiBurst": 0.01},
            budgets={"testPerfAsciiBurst": 1.0},
            tracked={"testPerfAsciiBurst", "testPerfTruecolorSgrBurst"})
        self.assertEqual((failed, missing), ([], []))
        self.assertTrue(any(line.startswith("INFO testPerfTruecolorSgrBurst")
                            and line.endswith("(no budget)") for line in report))
        self.assertTrue(any(line.startswith("OK testPerfAsciiBurst") for line in report))
        # A new benchmark goes to UNBUDGETED until a CI measurement exists.
        self.assertEqual(UNBUDGETED, frozenset())

    def test_over_budget_fails(self):
        lines = [timing_line(name, 0.01) for name in TRACKED_BENCHMARKS]
        lines.append(timing_line("testPerfAsciiBurst", BUDGETS["testPerfAsciiBurst"] * 10))
        result = self.check(lines)
        self.assertEqual(result.returncode, 1)
        self.assertIn("PERF-REGRESSION", result.stderr)
        self.assertNotIn("PERF-OK", result.stdout)

    def test_every_missing_tracked_benchmark_fails(self):
        for missing in TRACKED_BENCHMARKS:
            with self.subTest(missing=missing):
                lines = [timing_line(name, 0.01) for name in TRACKED_BENCHMARKS if name != missing]
                result = self.check(lines)
                self.assertEqual(result.returncode, 1, result.stdout)
                self.assertIn("PERF-MISSING", result.stderr)
                self.assertIn(missing, result.stderr)
                self.assertNotIn("PERF-OK", result.stdout)

    def test_renamed_benchmark_cannot_carry_the_old_budget(self):
        """perf.yml filters by class, so a renamed method still leaves Gradle green."""
        lines = [
            timing_line(name, 0.01)
            for name in TRACKED_BENCHMARKS
            if name != "testPerfAsciiBurst"
        ]
        lines.append(timing_line("testPerfAsciiBurstRenamed", 99.0))
        result = self.check(lines)
        self.assertEqual(result.returncode, 1)
        self.assertRegex(result.stderr, r"PERF-MISSING:.*testPerfAsciiBurst;")
        self.assertNotIn("Renamed", result.stderr)


class PerfTimingExtractTest(unittest.TestCase):
    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        # 25 filler tests slower than every tracked benchmark push the tracked
        # ones out of the "slowest 20" window.
        filler = [(f"testFiller{i:02d}", 0.5, False) for i in range(25)]
        self.perf_cases = filler + [(name, 0.01, False) for name in TRACKED_BENCHMARKS]

    def tearDown(self):
        self._tmp.cleanup()

    def extract(self):
        return run_script("perf_extract_timing.py", "aarch64", "timing.txt", cwd=self.root)

    def test_tracked_benchmarks_are_listed_even_outside_the_slowest_window(self):
        write_report(self.root, "terminal-emulator", PERF_CLASS, self.perf_cases)
        result = self.extract()
        self.assertEqual(result.returncode, 0, result.stderr)
        text = (self.root / "timing.txt").read_text()
        for name in TRACKED_BENCHMARKS:
            self.assertEqual(text.count(name), 1, f"{name} must be listed exactly once")
            line = next(l for l in text.splitlines() if name in l)
            self.assertRegex(line, LINE_RE.pattern)
            parts = line.strip().split()
            # Keep the same two-token row contract consumed by perf.yml's compare step.
            self.assertEqual(len(parts), 2, name)
            self.assertEqual(parts[0], f"{PERF_CLASS}.{name}", name)
            self.assertTrue(parts[1].endswith("s"), name)
            self.assertTrue(parts[1][:-1].replace(".", "").isdigit(), name)
        # The gate consumes what the extractor produced.
        gate = run_script("perf_check_thresholds.py", "timing.txt", cwd=self.root)
        self.assertEqual(gate.returncode, 0, gate.stderr)
        self.assertIn("PERF-OK", gate.stdout)
        for name in TRACKED_BENCHMARKS:
            self.assertIn(f"OK {name}", gate.stdout)
        self.assertNotIn("INFO", gate.stdout)

    def test_tracked_benchmark_without_a_junit_record_fails(self):
        missing = "testPerfTerminalRowSetCharCjk"
        cases = [c for c in self.perf_cases if c[0] != missing]
        write_report(self.root, "terminal-emulator", PERF_CLASS, cases)
        result = self.extract()
        self.assertEqual(result.returncode, 1)
        self.assertIn(missing, result.stderr)
        self.assertFalse((self.root / "timing.txt").exists(),
                         "no timing file may be written over a benchmark that did not run")

    def test_zero_tests_fails(self):
        write_report(self.root, "terminal-emulator", "Empty", [])
        result = self.extract()
        self.assertEqual(result.returncode, 1)


def modules_with_unit_tests():
    return sorted(p.parts[-3] for p in REPO.glob("*/src/test") if p.is_dir())


def x86_required_modules():
    """Modules named on the x86 verify_tests invocation (backslash continuations joined)."""
    logical, buffer = [], ""
    for line in (WORKFLOWS / "ci.yml").read_text().splitlines():
        if line.rstrip().endswith("\\"):
            buffer += line.rstrip()[:-1] + " "
            continue
        logical.append(buffer + line)
        buffer = ""
    lines = [line for line in logical if "--require-module=app" in line]
    if len(lines) != 1:
        raise AssertionError(f"expected one x86 verify_tests invocation, found {len(lines)}")
    return re.findall(r"--require-module=([\w-]+)", lines[0])


class VerifyTestsGuardTest(unittest.TestCase):
    ROSTER = ["app", "terminal-emulator", "terminal-view", "termux-shared", "support_ui"]

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        for module in self.ROSTER:
            write_report(self.root, module, f"com.termux.{module}.SampleTest",
                         [("testOne", 0.01, False)])

    def tearDown(self):
        self._tmp.cleanup()

    def guard(self, *modules):
        args = [f"--require-module={m}" for m in modules]
        return run_script("verify_tests.py", *args, cwd=self.root)

    def test_ci_yml_requires_every_module_that_has_unit_tests(self):
        self.assertEqual(sorted(x86_required_modules()), modules_with_unit_tests())

    def test_all_required_modules_reporting_tests_passes(self):
        result = self.guard(*self.ROSTER)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn("TOTAL tests=5 failures=0", result.stdout)

    def test_a_suite_that_disappeared_fails(self):
        """The old two-module roster stayed green here; the full roster must not."""
        import shutil
        shutil.rmtree(self.root / "terminal-view" / "build")
        old = self.guard("app", "terminal-emulator")
        self.assertEqual(old.returncode, 0, "old roster is expected to be vacuously green")
        new = self.guard(*self.ROSTER)
        self.assertEqual(new.returncode, 1)
        self.assertIn("terminal-view", new.stderr)

    def test_a_failure_in_any_report_fails(self):
        write_report(self.root, "termux-shared", "Broken", [("testBroken", 0.01, True)])
        result = self.guard(*self.ROSTER)
        self.assertEqual(result.returncode, 1)


if __name__ == "__main__":
    unittest.main()
