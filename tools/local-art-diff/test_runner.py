#!/usr/bin/env python3
"""Wrapper unit tests for tools/local-art-diff/run.py.

The protocol strings below are SYNTHETIC and exist only to exercise the real
parser / validator / comparator in run.py.  They are not runtime evidence and
must never be copied into report.json.  Actual evidence comes only from
executing the compiled LocalDiffProbe in a JVM or ART child.

Run:
    python3 tools/local-art-diff/test_runner.py
"""

import hashlib
import os
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))

import run as runner  # noqa: E402


ROSTER = runner.ROSTER


def digest(case_id):
    return hashlib.sha256(("synthetic:" + case_id).encode("utf-8")).hexdigest()


def protocol(cases=None, summary="SUMMARY\t9\t0", runtime="RUNTIME\tOpenJDK 64-Bit Server VM\t21.0.12", trailing="", checks=None):
    if cases is None:
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
    lines = [runtime] + list(cases)
    if checks is not None:
        lines.append(checks)
    if summary is not None:
        lines.append(summary)
    text = "\n".join(lines) + "\n" + trailing
    return text


class ValidProtocolTests(unittest.TestCase):
    def test_jvm_positive_control(self):
        parsed = runner.parse_protocol(protocol(), expected_runtime="jvm")
        self.assertTrue(parsed["ok"], parsed["errors"])
        self.assertEqual(parsed["runtime"]["name"], "OpenJDK 64-Bit Server VM")
        self.assertEqual(parsed["pass_count"], 9)
        self.assertEqual(parsed["fail_count"], 0)
        self.assertEqual(parsed["summary"]["total"], "9")
        self.assertEqual([case["id"] for case in parsed["cases"]], list(ROSTER))

    def test_art_positive_control(self):
        text = protocol(runtime="RUNTIME\tDalvik\t2.1.0")
        parsed = runner.parse_protocol(text, expected_runtime="art")
        self.assertTrue(parsed["ok"], parsed["errors"])
        self.assertEqual(parsed["runtime"], {"name": "Dalvik", "version": "2.1.0"})

    def test_checks_line_accepted(self):
        # The delivered Java driver emits CHECKS immediately before SUMMARY.
        parsed = runner.parse_protocol(
            protocol(checks="CHECKS\t1234\t5678"), expected_runtime="jvm"
        )
        self.assertTrue(parsed["ok"], parsed["errors"])
        self.assertEqual(parsed["checks"]["column_checks"], 1234)
        self.assertEqual(parsed["checks"]["observations"], 5678)

    def test_positive_control_with_trailing_newlines(self):
        parsed = runner.parse_protocol(protocol() + "\n\n", expected_runtime="jvm")
        self.assertTrue(parsed["ok"], parsed["errors"])

    def test_case_digest_map_complete(self):
        parsed = runner.parse_protocol(protocol())
        mapping = runner.case_digest_map(parsed)
        self.assertIsNotNone(mapping)
        self.assertEqual(set(mapping), set(ROSTER))
        for case_id in ROSTER:
            self.assertEqual(mapping[case_id], digest(case_id))

    def test_listing_positive_control(self):
        ok, ids, errors = runner.validate_listing("\n".join(ROSTER) + "\n")
        self.assertTrue(ok, errors)
        self.assertEqual(tuple(ids), ROSTER)

    def test_compare_equal(self):
        left = {case_id: digest(case_id) for case_id in ROSTER}
        right = dict(left)
        result = runner.compare_digests(left, right)
        self.assertTrue(result["ok"], result)
        self.assertEqual(result["matched"], 9)

    def test_compare_detects_mismatch(self):
        left = {case_id: digest(case_id) for case_id in ROSTER}
        right = dict(left)
        right["row-unicode"] = "0" * 64
        result = runner.compare_digests(left, right)
        self.assertFalse(result["ok"])
        self.assertEqual(result["matched"], 8)
        self.assertEqual(len(result["mismatches"]), 1)
        self.assertEqual(result["mismatches"][0]["case"], "row-unicode")

    def test_compare_rejects_incomplete_map(self):
        left = {case_id: digest(case_id) for case_id in ROSTER}
        right = dict(left)
        del right["row-random-80"]
        result = runner.compare_digests(left, right)
        self.assertFalse(result["ok"])
        self.assertTrue(result["missing"])

    def test_compare_rejects_none(self):
        result = runner.compare_digests(None, None)
        self.assertFalse(result["ok"])


class RejectionTests(unittest.TestCase):
    def assert_rejected(self, parsed, fragment=None):
        self.assertFalse(parsed["ok"], "expected rejection")
        if fragment is not None:
            joined = " | ".join(parsed["errors"])
            self.assertIn(fragment, joined)

    def test_empty_output(self):
        self.assert_rejected(runner.parse_protocol(""), "empty stdout")

    def test_none_output(self):
        self.assert_rejected(runner.parse_protocol(None), "empty stdout")

    def test_missing_runtime(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        text = "\n".join(cases + ["SUMMARY\t9\t0"]) + "\n"
        self.assert_rejected(runner.parse_protocol(text), "first line is not RUNTIME")

    def test_duplicate_runtime(self):
        text = protocol() + "RUNTIME\tOpenJDK 64-Bit Server VM\t21.0.12\n"
        self.assert_rejected(runner.parse_protocol(text), "SUMMARY is not the last line")

    def test_empty_runtime_name(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(runtime="RUNTIME\t\t21.0.12")),
            "empty name or version",
        )

    def test_empty_runtime_version(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(runtime="RUNTIME\tOpenJDK 64-Bit Server VM\t")),
            "empty name or version",
        )

    def test_missing_summary(self):
        self.assert_rejected(runner.parse_protocol(protocol(summary=None)), "missing SUMMARY")

    def test_summary_total_mismatch(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(summary="SUMMARY\t8\t0")),
            "SUMMARY total",
        )

    def test_summary_fail_mismatch(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(summary="SUMMARY\t9\t1")),
            "SUMMARY fail count",
        )

    def test_summary_claims_zero_but_fail_present(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[-1] = "CASE\trow-random-80\tFAIL\tZGV0YWls"
        self.assert_rejected(
            runner.parse_protocol(protocol(cases=cases)),
            "FAIL but SUMMARY says 0",
        )

    def test_fail_entry_rejected(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[4] = "CASE\trow-random-8\tFAIL\tZGV0YWls"
        self.assert_rejected(
            runner.parse_protocol(protocol(cases=cases, summary="SUMMARY\t9\t1")),
            "FAIL",
        )

    def test_fail_empty_detail(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tFAIL\t"
        self.assert_rejected(
            runner.parse_protocol(protocol(cases=cases, summary="SUMMARY\t9\t1")),
            "not non-empty base64",
        )

    def test_fail_invalid_base64(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tFAIL\t!!!not-base64!!!"
        self.assert_rejected(
            runner.parse_protocol(protocol(cases=cases, summary="SUMMARY\t9\t1")),
            "not non-empty base64",
        )

    def test_missing_case(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER[:-1]]
        self.assert_rejected(
            runner.parse_protocol(protocol(cases=cases)),
            "missing CASE 'row-random-80'",
        )

    def test_duplicate_case(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[1] = cases[0]
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "duplicate CASE")

    def test_unknown_case(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[3] = "CASE\trow-made-up\tPASS\t" + digest("made-up")
        self.assert_rejected(
            runner.parse_protocol(protocol(cases=cases)),
            "unknown CASE id 'row-made-up'",
        )

    def test_case_out_of_order(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0], cases[1] = cases[1], cases[0]
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "CASE order mismatch")

    def test_bad_digest_uppercase(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tPASS\t" + digest("row-ascii").upper()
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "64 lowercase hex")

    def test_bad_digest_short(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tPASS\t" + digest("row-ascii")[:63]
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "64 lowercase hex")

    def test_bad_digest_long(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tPASS\t" + digest("row-ascii") + "0"
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "64 lowercase hex")

    def test_bad_digest_non_hex(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tPASS\t" + "g" * 64
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "64 lowercase hex")

    def test_unknown_status(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tSKIP\t" + digest("row-ascii")
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "unknown status")

    def test_malformed_checks(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(checks="CHECKS\tx\ty")),
            "malformed CHECKS",
        )

    def test_checks_wrong_field_count(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(checks="CHECKS\t12")),
            "malformed CHECKS",
        )

    def test_checks_misplaced(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        text = protocol(cases=cases[:3] + ["CHECKS\t1\t2"] + cases[3:])
        self.assert_rejected(
            runner.parse_protocol(text),
            "CHECKS must immediately precede SUMMARY",
        )

    def test_duplicate_checks(self):
        text = protocol(checks="CHECKS\t1\t2") + "CHECKS\t1\t2\n"
        self.assert_rejected(runner.parse_protocol(text), "SUMMARY is not the last line")

    def test_extra_body_line(self):
        text = protocol() + "DEBUG\tsomething\n"
        self.assert_rejected(runner.parse_protocol(text), "SUMMARY is not the last line")

    def test_blank_line(self):
        lines = protocol().splitlines()
        lines.insert(3, "")
        text = "\n".join(lines) + "\n"
        self.assert_rejected(runner.parse_protocol(text), "blank line")

    def test_leading_blank_line(self):
        text = "\n" + protocol()
        self.assert_rejected(runner.parse_protocol(text), "first line is not RUNTIME")

    def test_short_case_fields(self):
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tPASS"
        self.assert_rejected(runner.parse_protocol(protocol(cases=cases)), "field count")

    def test_nonzero_rc(self):
        parsed = runner.parse_protocol(protocol(), rc=1)
        self.assert_rejected(parsed, "child rc=1")

    def test_timeout(self):
        parsed = runner.parse_protocol(protocol(), timed_out=True)
        self.assert_rejected(parsed, "timed out")

    def test_nonzero_rc_with_valid_looking_output(self):
        # Even a syntactically perfect stream cannot rescue a failed process.
        self.assert_rejected(runner.parse_protocol(protocol(), rc=137), "child rc=137")

    def test_jvm_rejects_art_runtime_name(self):
        text = protocol(runtime="RUNTIME\tDalvik\t2.1.0")
        self.assert_rejected(
            runner.parse_protocol(text, expected_runtime="jvm"),
            "JVM run reported ART runtime name",
        )

    def test_art_rejects_jvm_runtime_name(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(), expected_runtime="art"),
            "ART run reported JVM runtime name",
        )

    def test_unknown_runtime_name_rejected(self):
        self.assert_rejected(
            runner.parse_protocol(protocol(runtime="RUNTIME\tunknown\t0")),
            "RUNTIME name is not real",
        )

    def test_case_digest_map_none_for_rejected_run(self):
        parsed = runner.parse_protocol(protocol(), rc=1)
        self.assertIsNone(runner.case_digest_map(parsed))

    def test_two_identical_failures_are_not_a_pass(self):
        # This is the core anti-tautology rule: both sides can print the exact
        # same FAIL stream and the wrapper still refuses them.
        cases = ["CASE\t%s\tPASS\t%s" % (case_id, digest(case_id)) for case_id in ROSTER]
        cases[0] = "CASE\trow-ascii\tFAIL\tZGV0YWls"
        text = protocol(cases=cases, summary="SUMMARY\t9\t1")
        left = runner.parse_protocol(text)
        right = runner.parse_protocol(text)
        self.assertFalse(left["ok"])
        self.assertFalse(right["ok"])
        self.assertIsNone(runner.case_digest_map(left))
        self.assertIsNone(runner.case_digest_map(right))


class ListingRejectionTests(unittest.TestCase):
    def assert_listing_rejected(self, text, fragment):
        ok, ids, errors = runner.validate_listing(text)
        self.assertFalse(ok, "expected --list rejection for %r" % text)
        self.assertIn(fragment, " | ".join(errors))

    def test_empty_listing(self):
        self.assert_listing_rejected("", "empty --list output")

    def test_missing_listing_id(self):
        self.assert_listing_rejected("\n".join(ROSTER[:-1]) + "\n", "expected 9 ids, got 8")

    def test_duplicate_listing_id(self):
        ids = list(ROSTER)
        ids[-1] = ids[0]
        self.assert_listing_rejected("\n".join(ids) + "\n", "duplicate --list id")

    def test_unknown_listing_id(self):
        ids = list(ROSTER)
        ids[0] = "row-evil"
        self.assert_listing_rejected("\n".join(ids) + "\n", "unknown --list id 'row-evil'")

    def test_listing_order(self):
        ids = list(ROSTER)
        ids[0], ids[1] = ids[1], ids[0]
        self.assert_listing_rejected("\n".join(ids) + "\n", "--list order mismatch")

    def test_blank_listing_line(self):
        text = "\n".join(ROSTER) + "\n\n"
        self.assert_listing_rejected(text, "blank line")


class OutDirTests(unittest.TestCase):
    def setUp(self):
        self.base = Path(tempfile.mkdtemp(prefix="local-art-diff-test-"))

    def tearDown(self):
        shutil.rmtree(self.base, ignore_errors=True)

    def test_new_directory_accepted(self):
        target = self.base / "new-evidence"
        resolved, created = runner.prepare_out(str(target))
        self.assertEqual(resolved, target.resolve())
        self.assertTrue(created)
        self.assertTrue(resolved.is_dir())

    def test_empty_directory_accepted(self):
        target = self.base / "empty"
        target.mkdir()
        resolved, created = runner.prepare_out(str(target))
        self.assertEqual(resolved, target.resolve())
        self.assertFalse(created)

    def test_non_empty_directory_rejected(self):
        target = self.base / "dirty"
        target.mkdir()
        (target / "old-report.json").write_text("old evidence\n")
        with self.assertRaises(runner.UsageError) as ctx:
            runner.prepare_out(str(target))
        self.assertIn("refusing to clean or overwrite", str(ctx.exception))
        self.assertTrue((target / "old-report.json").is_file(), "old evidence must survive")

    def test_file_rejected(self):
        target = self.base / "file"
        target.write_text("x")
        with self.assertRaises(runner.UsageError):
            runner.prepare_out(str(target))

    def test_symlink_rejected(self):
        real = self.base / "real"
        real.mkdir()
        link = self.base / "link"
        try:
            os.symlink(str(real), str(link))
        except (OSError, NotImplementedError) as exc:
            self.skipTest("symlinks unavailable: %s" % exc)
        with self.assertRaises(runner.UsageError) as ctx:
            runner.prepare_out(str(link))
        self.assertIn("symlink", str(ctx.exception))

    def test_missing_parent_rejected(self):
        target = self.base / "no-such-parent" / "out"
        with self.assertRaises(runner.UsageError):
            runner.prepare_out(str(target))


class RefResolutionTests(unittest.TestCase):
    def test_default_refs_resolve_to_full_sha(self):
        if not (runner.REPO / ".git").exists():
            self.skipTest("not in a git worktree")
        for ref in (
            runner.DEFAULT_SHARED_REF,
            runner.DEFAULT_ORACLE_REF,
            runner.DEFAULT_CANDIDATE_REF,
        ):
            full = runner.resolve_commit(ref)
            self.assertRegex(full, r"^[0-9a-f]{40}$")
        self.assertEqual(runner.resolve_commit(runner.DEFAULT_SHARED_REF), runner.DEFAULT_SHARED_REF)
        self.assertEqual(runner.resolve_commit(runner.DEFAULT_ORACLE_REF), runner.DEFAULT_ORACLE_REF)


if __name__ == "__main__":
    print("NOTE: all protocol strings in this file are synthetic wrapper test fixtures.")
    unittest.main(verbosity=2)
