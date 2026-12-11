#!/usr/bin/env python3
"""Fail the perf job when a tracked benchmark regresses past its budget.

Usage: python3 perf_check_thresholds.py <perf-timing.txt>

Reads the timing artifact produced by perf_extract_timing.py and compares
the individual-test wall times against the budgets below. Budgets are set
with ~4x headroom over the measured numbers so normal CI jitter passes, but
a structural regression (e.g. the old O(columns^2) row scans or the
per-code-point binary-search width lookup) fails loudly.

Measured on 2026-12-11 in perf run 48728950235 (the slower of the x86_64 and
aarch64 legs, seconds):
  testPerfMixedCjkBurst                           0.241   budget 0.6
  testPerfWorkerSnapshotMailboxMixedCjkBurst      0.199   budget 0.6
  testPerfAsciiBurst                              0.216   budget 1.0
  testPerfCsiColorBurst                           0.038   budget 0.5
  testPerfTerminalRowFindStartOfColumnCjk         0.016   budget 0.1
  testPerfTerminalRowSetCharCjk                   0.105   budget 0.5
  testPerfTruecolorSgrBurst                       0.072   budget 0.3
  testPerfWcWidthCjkLookup                        0.123   budget 0.5
  testPerfWorkerSnapshotMailboxAsciiBurst         0.133   budget 0.6
The first four budgets predate that run and were left as they were. The other
five were set from it at ~4x the slower leg, rounded up to 0.1 s.

All nine PerfBenchmarkTest methods are tracked for presence. A tracked
benchmark with no line in the timing file FAILS the gate: perf.yml filters
tests by class, so renaming or deleting a benchmark method still leaves
Gradle green, and a warning here would let tracking vanish silently.
perf_extract_timing.py always lists tracked benchmarks, so a missing line
means the test did not run or was not recorded. Removing a benchmark means
removing it from BUDGETS in the same change.

A new benchmark goes to UNBUDGETED first: it is tracked for presence and
reported as INFO until a CI measurement exists for it. Do not invent a
budget without a measurement.
"""
import re
import sys

BUDGETS = {
    "testPerfMixedCjkBurst": 0.6,
    "testPerfWorkerSnapshotMailboxMixedCjkBurst": 0.6,
    "testPerfAsciiBurst": 1.0,
    "testPerfCsiColorBurst": 0.5,
    "testPerfTerminalRowFindStartOfColumnCjk": 0.1,
    "testPerfTerminalRowSetCharCjk": 0.5,
    "testPerfTruecolorSgrBurst": 0.3,
    "testPerfWcWidthCjkLookup": 0.5,
    "testPerfWorkerSnapshotMailboxAsciiBurst": 0.6,
}

# Benchmarks awaiting a CI measurement. Presence-checked and reported as INFO.
UNBUDGETED = frozenset()

TRACKED_BENCHMARKS = frozenset(BUDGETS) | UNBUDGETED

LINE_RE = re.compile(r"^\s+([\w.]+)\.([\w]+)\s+([0-9.]+)s$")


def evaluate(measured, budgets=BUDGETS, tracked=TRACKED_BENCHMARKS):
    """Return (report lines, over-budget names, names without a timing record)."""
    report, failed, missing = [], [], []
    for name in sorted(tracked):
        budget = budgets.get(name)
        actual = measured.get(name)
        if actual is None:
            missing.append(name)
            shown = "no budget" if budget is None else f"budget {budget:.1f}s"
            report.append(f"MISSING {name:45s} no timing record ({shown})")
            continue
        if budget is None:
            report.append(f"INFO {name:45s} {actual:6.3f}s (no budget)")
            continue
        status = "OK" if actual <= budget else "FAIL"
        if status == "FAIL":
            failed.append(name)
        report.append(f"{status} {name:45s} {actual:6.3f}s (budget {budget:.1f}s)")
    return report, failed, missing


def main() -> int:
    path = sys.argv[1] if len(sys.argv) > 1 else "perf-timing.txt"
    try:
        with open(path) as f:
            lines = f.readlines()
    except OSError as e:
        print(f"ERROR: cannot read timing file {path}: {e}", file=sys.stderr)
        return 1

    measured = {}
    for line in lines:
        m = LINE_RE.match(line)
        if m:
            measured[m.group(2)] = float(m.group(3))

    report, failed, missing = evaluate(measured)
    for line in report:
        print(line)
    if missing:
        print("PERF-MISSING: tracked benchmark(s) with no timing record: "
              + ", ".join(missing)
              + "; see .github/workflows/perf_check_thresholds.py", file=sys.stderr)
        return 1
    if failed:
        print("PERF-REGRESSION: tracked benchmark(s) exceeded their budget: "
              + ", ".join(failed)
              + "; see .github/workflows/perf_check_thresholds.py", file=sys.stderr)
        return 1
    print("PERF-OK")
    return 0


if __name__ == "__main__":
    sys.exit(main())
