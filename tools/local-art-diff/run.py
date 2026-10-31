#!/usr/bin/env python3
"""Local JVM/ART differential runner for com.termux.terminal.TerminalRow.

This is an evidence generator, not a test-framework shortcut.  It freezes the
three real production sources from git objects (never from the hot worktree),
compiles an independent jar and DEX for the oracle side and for the candidate
side, runs each side in a fresh JVM or ART process, and validates the fixed
LocalDiffProbe protocol independently on every side before comparing digests.

Evidence layout and comparison semantics:
  * each side gets its own classes dir, jar and 0444 DEX; no class loader or
    classpath is ever shared between the oracle and candidate processes;
  * the fixed roster is validated independently for every (runtime, side) run,
    not inferred from the other side;
  * an optional ``CHECKS<TAB>column_checks<TAB>observations`` line is accepted
    immediately before SUMMARY and recorded, because the delivered Java driver
    emits it; all other extra lines are rejected;
  * ART uses the local bare-ART recipe (``-Xallowinmemorycompilation`` plus an
    explicit boot classpath) and never assumes the ambient BOOTCLASSPATH;
  * child CPU times are whole-process lifetimes including VM startup, not
    steady-state throughput.

Deliberate boundaries:
  * no Android stub sources and no generated production source;
  * no global environment, system property, package-manager or root changes;
  * ART only runs after an explicit --authorize-local-art flag;
  * every build artifact, cache, temporary directory, ANDROID_DATA and
    dalvik-cache lives below --out (or below a private mkdtemp when --out is
    omitted).  A non-empty output directory is never cleaned or overwritten.

The wrapper is intentionally stricter than "the two sides agree": every one of
the four (runtime, side) runs must independently produce the fixed 9-case
roster, a RUNTIME line, only PASS entries with 64 lowercase hex digests, a
matching SUMMARY, rc=0 and non-empty stdout.  Two sides failing identically
therefore still fails.
"""

import argparse
import base64
import hashlib
import json
import os
import platform
import re
import resource
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import time
import traceback
import zipfile
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
SRC_REL = Path("terminal-emulator/src/main/java/com/termux/terminal")
DRIVER_REL_CANDIDATES = (
    Path("java/src/com/termux/terminal/LocalDiffProbe.java"),
    Path("java/com/termux/terminal/LocalDiffProbe.java"),
)
DRIVER_CLASS = "com.termux.terminal.LocalDiffProbe"
ROW_NAME = "TerminalRow.java"
SHARED_NAMES = ("WcWidth.java", "TextStyle.java")
SOURCE_NAMES = SHARED_NAMES + (ROW_NAME,)

DEFAULT_SHARED_REF = "0b5e92864888b5c960b013d6a72bf48b7353d157"
DEFAULT_ORACLE_REF = "48926c2932e54ee76d72dc825e871843227df275"
DEFAULT_CANDIDATE_REF = "HEAD"

# Fixed protocol roster, in mandatory order.  Never derive this from output.
ROSTER = (
    "row-ascii",
    "row-unicode",
    "row-overwrite",
    "row-copy-clear",
    "row-random-8",
    "row-random-13",
    "row-random-24",
    "row-random-40",
    "row-random-80",
)

DIGEST_RE = re.compile(r"^[0-9a-f]{64}$")
FULL_SHA_RE = re.compile(r"^[0-9a-f]{40}$")

ALLOWED_CLASS_PACKAGE = "Lcom/termux/terminal/"
REQUIRED_DEX_CLASSES = (
    "Lcom/termux/terminal/LocalDiffProbe;",
    "Lcom/termux/terminal/TerminalRow;",
    "Lcom/termux/terminal/WcWidth;",
    "Lcom/termux/terminal/TextStyle;",
)
ALLOWED_JAVA_PACKAGE = "com.termux.terminal."
REQUIRED_JAVA_CLASSES = (
    "com.termux.terminal.LocalDiffProbe",
    "com.termux.terminal.TerminalRow",
    "com.termux.terminal.WcWidth",
    "com.termux.terminal.TextStyle",
)

DEFAULT_D8_CANDIDATES = (
    "~/android-sdk/build-tools/35.0.0/lib/d8.jar",
    "~/android-sdk/build-tools/34.0.0/lib/r8.jar",
)
DEFAULT_ANDROID_JAR = "~/android-sdk/platforms/android-36/android.jar"
DEFAULT_DALVIKM64 = "/apex/com.android.art/bin/dalvikvm64"

# Exact bare-ART boot classpath proven on this device.  Ambient BOOTCLASSPATH
# alone aborts before running the probe.  The nine-member native-oracle baseline
# (core-icu4j and framework-graphics included) is extended with conscrypt.jar:
# MessageDigest/SHA-256 needs the JCA providers in conscrypt on this ROM.
# See references/dalvikvm64-bare-art-oracle.md in the
# android-bare-dalvikvm-harness skill.
ART_BOOT_JARS = (
    "/apex/com.android.art/javalib/core-oj.jar",
    "/apex/com.android.art/javalib/core-libart.jar",
    "/apex/com.android.art/javalib/okhttp.jar",
    "/apex/com.android.art/javalib/bouncycastle.jar",
    "/apex/com.android.art/javalib/apache-xml.jar",
    "/apex/com.android.i18n/javalib/core-icu4j.jar",
    "/system/framework/framework.jar",
    "/system/framework/framework-graphics.jar",
    "/system/framework/ext.jar",
    "/apex/com.android.conscrypt/javalib/conscrypt.jar",
)

MAX_SOURCE_BYTES = 5 * 1024 * 1024


class UsageError(Exception):
    """Bad invocation or unsafe output directory."""


class Failure(Exception):
    """A named pipeline stage failed."""

    def __init__(self, stage, message):
        super().__init__(message)
        self.stage = stage
        self.message = message


class ArtBlocked(Exception):
    """ART is not runnable in this process environment; do not fake a run."""


def utc_now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def sha_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def command_output(argv, cwd=None, env=None, timeout=120):
    """Run a helper command and return (rc, stdout_bytes, stderr_bytes)."""
    proc = subprocess.run(
        [str(item) for item in argv],
        cwd=str(cwd) if cwd is not None else None,
        env=env,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=timeout,
        check=False,
    )
    return proc.returncode, proc.stdout, proc.stderr


def git_env():
    env = dict(os.environ)
    env.update(
        {
            "GIT_PAGER": "cat",
            "GIT_TERMINAL_PROMPT": "0",
            "LC_ALL": "C",
        }
    )
    return env


def resolve_commit(ref):
    """Resolve any commit-ish to a full lowercase 40-hex commit id."""
    if not isinstance(ref, str) or not ref.strip():
        raise UsageError("empty git ref")
    ref = ref.strip()
    try:
        rc, out, err = command_output(
            ["git", "-C", str(REPO), "rev-parse", "--verify", "--quiet", ref + "^{commit}"],
            env=git_env(),
            timeout=60,
        )
    except subprocess.TimeoutExpired:
        raise UsageError("git rev-parse timed out for ref %r" % ref)
    full = out.decode("ascii", "replace").strip()
    if rc != 0 or not FULL_SHA_RE.match(full):
        detail = err.decode("utf-8", "replace").strip()
        raise UsageError("cannot resolve git ref %r in %s: %s" % (ref, REPO, detail or "not a commit"))
    return full


def git_blob(commit, relpath):
    try:
        rc, out, err = command_output(
            ["git", "-C", str(REPO), "show", "%s:%s" % (commit, relpath.as_posix())],
            env=git_env(),
            timeout=120,
        )
    except subprocess.TimeoutExpired:
        raise Failure("freeze", "git show timed out for %s:%s" % (commit, relpath))
    if rc != 0:
        detail = err.decode("utf-8", "replace").strip()
        raise Failure("freeze", "git show %s:%s failed: %s" % (commit, relpath, detail or "rc=%d" % rc))
    if not out:
        raise Failure("freeze", "git show returned empty content for %s:%s" % (commit, relpath))
    return out


def write_frozen(path, data, role):
    """Write immutable evidence bytes and prove the on-disk copy matches."""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with open(tmp, "wb") as handle:
        handle.write(data)
    os.chmod(tmp, 0o444)
    os.replace(tmp, path)
    got = sha_file(path)
    want = sha_bytes(data)
    if got != want:
        raise Failure("freeze", "frozen copy hash mismatch for %s (%s): %s != %s" % (role, path, got, want))
    return want


def ensure_source_bytes(data, role):
    if len(data) > MAX_SOURCE_BYTES:
        raise Failure("freeze", "%s is unexpectedly large (%d bytes)" % (role, len(data)))
    if b"\x00" in data:
        raise Failure("freeze", "%s contains NUL bytes; refusing to compile" % role)
    try:
        data.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise Failure("freeze", "%s is not valid UTF-8: %s" % (role, exc))


def prepare_out(explicit):
    """Return a fresh, self-owned, empty evidence directory.

    Never removes or reuses an existing non-empty directory.
    """
    if explicit:
        path = Path(explicit).expanduser()
        if path.is_symlink():
            raise UsageError("--out must not be a symlink: %s" % path)
        if path.exists():
            if not path.is_dir():
                raise UsageError("--out exists and is not a directory: %s" % path)
            st = path.stat()
            if st.st_uid != os.getuid():
                raise UsageError("--out is not owned by uid %d: %s" % (os.getuid(), path))
            try:
                entries = list(path.iterdir())
            except OSError as exc:
                raise UsageError("cannot inspect --out %s: %s" % (path, exc))
            if entries:
                raise UsageError(
                    "--out must be new or empty; refusing to clean or overwrite %d existing entries in %s"
                    % (len(entries), path)
                )
            if not os.access(path, os.W_OK | os.X_OK):
                raise UsageError("--out is not writable: %s" % path)
            return path.resolve(), False
        parent = path.parent
        if not parent.is_dir():
            raise UsageError("parent directory for --out does not exist: %s" % parent)
        if not os.access(parent, os.W_OK | os.X_OK):
            raise UsageError("parent directory for --out is not writable: %s" % parent)
        try:
            path.mkdir(mode=0o700)
        except OSError as exc:
            raise UsageError("cannot create --out %s: %s" % (path, exc))
        return path.resolve(), True

    base = os.environ.get("TMPDIR") or None
    try:
        path = Path(tempfile.mkdtemp(prefix="termux-local-art-diff-", dir=base)).resolve()
    except OSError as exc:
        raise UsageError("cannot create private mkdtemp under TMPDIR=%r: %s" % (base, exc))
    return path, True


def dex_declared_classes(path):
    """Read class descriptors from a standard DEX (no disassembler needed)."""
    data = Path(path).read_bytes()
    if not data.startswith(b"dex\n") or len(data) < 112:
        raise Failure("dex", "not a standard DEX file: %s" % path)
    try:
        strings_n, strings_off = struct.unpack_from("<II", data, 56)
        types_n, types_off = struct.unpack_from("<II", data, 64)
        classes_n, classes_off = struct.unpack_from("<II", data, 96)
    except struct.error as exc:
        raise Failure("dex", "truncated DEX header for %s: %s" % (path, exc))

    if strings_off + strings_n * 4 > len(data) or types_off + types_n * 4 > len(data):
        raise Failure("dex", "DEX id tables out of range: %s" % path)
    if classes_off + classes_n * 32 > len(data):
        raise Failure("dex", "DEX class_defs out of range: %s" % path)

    strings = []
    for index in range(strings_n):
        off = struct.unpack_from("<I", data, strings_off + index * 4)[0]
        if off >= len(data):
            raise Failure("dex", "DEX string offset out of range: %s" % path)
        pos = off
        value = 0
        shift = 0
        while True:
            if pos >= len(data) or shift > 28:
                raise Failure("dex", "invalid DEX uleb128 string length: %s" % path)
            byte = data[pos]
            pos += 1
            value |= (byte & 0x7F) << shift
            if byte < 0x80:
                break
            shift += 7
        end = data.find(b"\x00", pos)
        if end < 0 or pos + value > len(data):
            raise Failure("dex", "unterminated DEX string: %s" % path)
        strings.append(data[pos:pos + value].decode("utf-8", "replace"))

    types = []
    for index in range(types_n):
        string_index = struct.unpack_from("<I", data, types_off + index * 4)[0]
        if string_index >= len(strings):
            raise Failure("dex", "DEX type references missing string: %s" % path)
        types.append(strings[string_index])

    classes = set()
    for index in range(classes_n):
        type_index = struct.unpack_from("<I", data, classes_off + index * 32)[0]
        if type_index >= len(types):
            raise Failure("dex", "DEX class_def references missing type: %s" % path)
        classes.add(types[type_index])
    return classes


def class_descriptor_allowed(descriptor):
    # The compile invocation is explicit and -implicit:none, so every emitted
    # class must come from the four frozen .java files.  Allowing any class in
    # this package keeps driver helper classes legal while still rejecting
    # bundled Android/framework stubs.
    return descriptor.startswith(ALLOWED_CLASS_PACKAGE)


def java_name_allowed(name):
    return name.startswith(ALLOWED_JAVA_PACKAGE)


def validate_listing(text, roster=ROSTER):
    """Validate driver --list output.  Returns (ok, ids, errors)."""
    errors = []
    if not text:
        return False, [], ["empty --list output"]
    lines = text.splitlines()
    if any(line == "" for line in lines):
        errors.append("blank line in --list output")
    ids = [line for line in lines if line != ""]
    if len(ids) != len(roster):
        errors.append("--list expected %d ids, got %d" % (len(roster), len(ids)))
    seen = set()
    for position, case_id in enumerate(ids):
        if case_id in seen:
            errors.append("duplicate --list id %r" % case_id)
            continue
        seen.add(case_id)
        if case_id not in roster:
            errors.append("unknown --list id %r" % case_id)
        elif position < len(roster) and case_id != roster[position]:
            errors.append("--list order mismatch at %d: %r != %r" % (position, case_id, roster[position]))
    for case_id in roster:
        if case_id not in seen:
            errors.append("missing --list id %r" % case_id)
    return not errors, ids, errors


def parse_protocol(text, roster=ROSTER, rc=0, timed_out=False, expected_runtime=None):
    """Strictly parse one LocalDiffProbe stdout stream.

    A run only passes if this function reports ok=True.  Equality between two
    sides is evaluated later and can never turn a rejected run into a pass.
    An optional CHECKS line immediately before SUMMARY is validated and kept.
    """
    errors = []
    if timed_out:
        errors.append("child timed out")
    if rc != 0:
        errors.append("child rc=%r" % (rc,))
    if text is None or text == "":
        return {
            "ok": False,
            "errors": errors + ["empty stdout"],
            "runtime": None,
            "cases": [],
            "summary": None,
            "checks": None,
            "pass_count": 0,
            "fail_count": 0,
        }

    lines = text.splitlines()
    # Trailing blank lines are harmless newline noise; interior blank lines and
    # leading blank lines are still rejected below as protocol violations.
    while lines and lines[-1] == "":
        lines.pop()
    if not lines:
        errors.append("stdout contained no lines")
        return {
            "ok": False,
            "errors": errors,
            "runtime": None,
            "cases": [],
            "summary": None,
            "checks": None,
            "pass_count": 0,
            "fail_count": 0,
        }

    runtime = None
    cases = []
    summary = None
    checks = None
    seen = set()

    first = lines[0]
    fields = first.split("\t")
    if len(fields) != 3 or fields[0] != "RUNTIME":
        errors.append("first line is not RUNTIME\\t<name>\\t<version>: %r" % first)
    else:
        name, version = fields[1], fields[2]
        if not name.strip() or not version.strip():
            errors.append("RUNTIME has empty name or version: %r" % first)
        elif name.strip().lower() in ("unknown", "null"):
            errors.append("RUNTIME name is not real: %r" % name)
        else:
            runtime = {"name": name, "version": version}
            if expected_runtime == "jvm" and name.strip().lower() in ("dalvik", "art"):
                errors.append("JVM run reported ART runtime name %r" % name)
            if expected_runtime == "art" and (
                "openjdk" in name.strip().lower() or "hotspot" in name.strip().lower()
            ):
                errors.append("ART run reported JVM runtime name %r" % name)

    body = lines[1:]
    if not body:
        errors.append("no CASE or SUMMARY lines")
    elif body[-1].split("\t")[0] != "SUMMARY":
        errors.append("last line is not SUMMARY: %r" % body[-1])

    for index, line in enumerate(body):
        if line == "":
            errors.append("blank line at output line %d" % (index + 2))
            continue
        fields = line.split("\t")
        if fields[0] == "CHECKS":
            if checks is not None:
                errors.append("duplicate CHECKS line")
                continue
            if index != len(body) - 2:
                errors.append("CHECKS must immediately precede SUMMARY")
                continue
            if (
                len(fields) != 3
                or not fields[1].isdigit()
                or not fields[2].isdigit()
            ):
                errors.append("malformed CHECKS line: %r" % line)
                continue
            checks = {
                "column_checks": int(fields[1]),
                "observations": int(fields[2]),
                "raw": line,
            }
            continue
        if fields[0] == "SUMMARY":
            if index != len(body) - 1:
                errors.append("SUMMARY is not the last line")
                continue
            if len(fields) != 3:
                errors.append("SUMMARY field count is %d, expected 3" % len(fields))
                continue
            summary = {"total": fields[1], "fail": fields[2], "raw": line}
            if fields[1] != str(len(roster)):
                errors.append("SUMMARY total %r != %d" % (fields[1], len(roster)))
            if fields[2] != "0":
                errors.append("SUMMARY fail count %r != 0" % fields[2])
            continue
        if fields[0] != "CASE":
            errors.append("unknown output line: %r" % line)
            continue
        if len(fields) != 4:
            errors.append("CASE field count is %d, expected 4: %r" % (len(fields), line))
            continue
        case_id, status, payload = fields[1], fields[2], fields[3]
        if case_id in seen:
            errors.append("duplicate CASE %r" % case_id)
            continue
        seen.add(case_id)
        position = len(cases)
        if case_id not in roster:
            errors.append("unknown CASE id %r" % case_id)
        elif position >= len(roster) or case_id != roster[position]:
            errors.append("CASE order mismatch at %d: %r != %r" % (position, case_id, roster[position]))
        if status == "PASS":
            if not DIGEST_RE.match(payload):
                errors.append("CASE %r PASS digest is not 64 lowercase hex: %r" % (case_id, payload))
            cases.append({"id": case_id, "status": "PASS", "digest": payload})
        elif status == "FAIL":
            detail_ok = False
            if payload:
                try:
                    decoded = base64.b64decode(payload, validate=True)
                    detail_ok = bool(decoded)
                except Exception:
                    detail_ok = False
            if not detail_ok:
                errors.append("CASE %r FAIL detail is not non-empty base64: %r" % (case_id, payload))
            cases.append({"id": case_id, "status": "FAIL", "detail": payload})
        else:
            errors.append("CASE %r has unknown status %r" % (case_id, status))
            cases.append({"id": case_id, "status": status, "payload": payload})

    for case_id in roster:
        if case_id not in seen:
            errors.append("missing CASE %r" % case_id)
    if summary is None:
        errors.append("missing SUMMARY")
    elif summary["fail"] != "0":
        errors.append("SUMMARY reports failures")
    fail_count = sum(1 for case in cases if case["status"] == "FAIL")
    if summary is not None and summary["fail"] == "0" and fail_count:
        errors.append("%d CASE lines are FAIL but SUMMARY says 0" % fail_count)
    pass_count = sum(1 for case in cases if case["status"] == "PASS")
    if len(cases) != len(roster):
        errors.append("expected %d CASE lines, got %d" % (len(roster), len(cases)))
    if any(case["status"] == "FAIL" for case in cases):
        errors.append("one or more CASE entries are FAIL")

    return {
        "ok": not errors,
        "errors": errors,
        "runtime": runtime,
        "cases": cases,
        "summary": summary,
        "checks": checks,
        "pass_count": pass_count,
        "fail_count": fail_count,
    }


def case_digest_map(parsed):
    if not parsed or not parsed.get("ok"):
        return None
    result = {}
    for case in parsed["cases"]:
        if case["status"] != "PASS":
            return None
        result[case["id"]] = case["digest"]
    if set(result) != set(ROSTER):
        return None
    return result


def compare_digests(left, right, roster=ROSTER):
    """Compare two complete PASS digest maps from the same runtime."""
    result = {"ok": False, "matched": 0, "mismatches": [], "missing": []}
    if left is None or right is None:
        result["missing"] = ["one or both digest maps unavailable"]
        return result
    for case_id in roster:
        if case_id not in left:
            result["missing"].append("left:%s" % case_id)
            continue
        if case_id not in right:
            result["missing"].append("right:%s" % case_id)
            continue
        if left[case_id] != right[case_id]:
            result["mismatches"].append(
                {"case": case_id, "left": left[case_id], "right": right[case_id]}
            )
        else:
            result["matched"] += 1
    result["ok"] = not result["missing"] and not result["mismatches"]
    return result


def find_tool(explicit, names, label):
    candidates = []
    if explicit:
        candidates.append(explicit)
    candidates.extend(names)
    for candidate in candidates:
        expanded = os.path.expanduser(str(candidate))
        if os.path.sep in expanded:
            path = Path(expanded)
            if path.is_file() and os.access(path, os.X_OK):
                return str(path.resolve())
        else:
            found = shutil.which(expanded)
            if found:
                return found
    raise Failure("tools", "%s not found; tried %s" % (label, candidates))


def find_d8_jar(explicit):
    candidates = [explicit] if explicit else list(DEFAULT_D8_CANDIDATES)
    for candidate in candidates:
        path = Path(os.path.expanduser(str(candidate)))
        if path.is_file():
            return str(path.resolve())
    raise Failure("tools", "D8 jar not found; tried %s" % candidates)


def find_android_jar(explicit):
    path = Path(os.path.expanduser(explicit or DEFAULT_ANDROID_JAR))
    if not path.is_file():
        raise Failure("tools", "android.jar not found: %s" % path)
    return str(path.resolve())


def version_line(argv):
    try:
        rc, out, err = command_output(argv, timeout=60)
    except Exception as exc:
        return "unavailable: %s" % exc
    text = (out + err).decode("utf-8", "replace").strip().splitlines()
    return text[0] if text else "rc=%d, no version text" % rc


class Runner:
    def __init__(self, args, out_dir, refs, started_at):
        self.args = args
        self.out = out_dir
        self.refs = refs
        self.started_at = started_at
        self.stages = {}
        self.errors = []
        self.tools = {}
        self.driver = {}
        self.sources = {}
        self.sides = {}
        self.runs = {}
        self.comparisons = {}
        self.art = {"authorized": bool(args.authorize_local_art), "preflight": "not_run"}
        self.frozen = []  # (path, sha, role)
        self.report_path = None
        self.finished_at = None
        self._stage_order = (
            "tools",
            "freeze",
            "compile",
            "dex",
            "list",
            "run_jvm",
            "run_art",
            "compare",
            "report",
        )
        for name in self._stage_order:
            self.stages[name] = {"status": "pending", "detail": ""}

    # ---------------------------------------------------------------- stages
    def set_stage(self, name, status, detail=""):
        self.stages[name] = {"status": status, "detail": detail}

    def fail(self, stage, message):
        self.errors.append({"stage": stage, "message": message})
        self.set_stage(stage, "failed", message)

    def blocked(self, stage, message):
        self.errors.append({"stage": stage, "message": message})
        self.set_stage(stage, "blocked", message)

    def _mkdirs(self):
        for rel in ("build", "build/src", "build/tmp", "build/home", "logs", "run"):
            (self.out / rel).mkdir(mode=0o700, parents=True, exist_ok=True)

    # ---------------------------------------------------------------- tools
    def discover_tools(self):
        self._mkdirs()
        java = find_tool(self.args.java, ["java"], "java")
        javac = find_tool(self.args.javac, ["javac"], "javac")
        jar = find_tool(self.args.jar, ["jar"], "jar")
        d8_jar = find_d8_jar(self.args.d8_jar)
        android_jar = find_android_jar(self.args.android_jar)
        dalvikvm = Path(os.path.expanduser(self.args.dalvikvm or DEFAULT_DALVIKM64))
        if "art" in self.args.runtime_list:
            if not dalvikvm.is_file():
                raise Failure("tools", "dalvikvm binary not found: %s" % dalvikvm)
            if not os.access(dalvikvm, os.X_OK):
                raise Failure("tools", "dalvikvm is not executable: %s" % dalvikvm)
            dalvik_info = {
                "path": str(dalvikvm.resolve()),
                "sha256": sha_file(dalvikvm),
                "version": version_line([str(dalvikvm), "-help"]),
                "checked": True,
            }
        else:
            dalvik_info = {
                "path": str(dalvikvm),
                "sha256": None,
                "version": None,
                "checked": False,
                "note": "not required because ART was not requested",
            }

        self.tools = {
            "java": {"path": java, "sha256": sha_file(java), "version": version_line([java, "-version"])},
            "javac": {"path": javac, "sha256": sha_file(javac), "version": version_line([javac, "-version"])},
            "jar": {"path": jar, "sha256": sha_file(jar), "version": version_line([jar, "--version"])},
            "d8_jar": {
                "path": d8_jar,
                "sha256": sha_file(d8_jar),
                "version": version_line(
                    [java, "-cp", d8_jar, "com.android.tools.r8.D8", "--version"]
                ),
            },
            "android_jar": {"path": android_jar, "sha256": sha_file(android_jar)},
            "dalvikvm": dalvik_info,
        }
        self.set_stage("tools", "ok")

    def child_env(self, label, runtime=None, run_dir=None):
        """Isolated child env: no ambient loader injection, private HOME/TMP."""
        if run_dir is None:
            home = self.out / "build" / "home" / label
            tmp = self.out / "build" / "tmp" / label
        else:
            home = Path(run_dir) / "home"
            tmp = Path(run_dir) / "tmp"
        home.mkdir(parents=True, exist_ok=True)
        tmp.mkdir(parents=True, exist_ok=True)
        env = dict(os.environ)
        removed = []
        for key in (
            "LD_PRELOAD",
            "LD_LIBRARY_PATH",
            "CLASSPATH",
            "JAVA_TOOL_OPTIONS",
            "_JAVA_OPTIONS",
            "JDK_JAVA_OPTIONS",
        ):
            if key in env:
                env.pop(key, None)
                removed.append(key)
        env.update(
            {
                "HOME": str(home),
                "TMPDIR": str(tmp),
                "TMP": str(tmp),
                "TEMP": str(tmp),
                "XDG_CACHE_HOME": str(home / ".cache"),
            }
        )
        record = {
            "removed": removed,
            "HOME": str(home),
            "TMPDIR": str(tmp),
            "TMP": str(tmp),
            "TEMP": str(tmp),
            "XDG_CACHE_HOME": str(home / ".cache"),
        }
        if runtime == "art":
            android_data = Path(run_dir) / "android-data"
            (android_data / "dalvik-cache").mkdir(parents=True, exist_ok=True)
            # Bare ART gets an explicit 9-member -Xbootclasspath.  Ambient
            # BOOTCLASSPATH/DEX2OATBOOTCLASSPATH values are removed so the
            # evidence never depends on shell leakage or another session.
            removed_art = []
            for key in ("BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH"):
                if key in env:
                    env.pop(key, None)
                    removed_art.append(key)
            env["ANDROID_DATA"] = str(android_data)
            env["ANDROID_ROOT"] = "/system"
            env["ANDROID_ART_ROOT"] = "/apex/com.android.art"
            env["ANDROID_I18N_ROOT"] = "/apex/com.android.i18n"
            env["ANDROID_TZDATA_ROOT"] = "/apex/com.android.tzdata"
            record["ANDROID_DATA"] = str(android_data)
            record["ANDROID_ROOT"] = env.get("ANDROID_ROOT")
            record["ANDROID_ART_ROOT"] = env.get("ANDROID_ART_ROOT")
            record["ANDROID_I18N_ROOT"] = env.get("ANDROID_I18N_ROOT")
            record["ANDROID_TZDATA_ROOT"] = env.get("ANDROID_TZDATA_ROOT")
            record["ambient_boot_env_removed"] = removed_art
        return env, record

    def spawn(self, label, argv, cwd, env, timeout, sample_cpu=False, stage=None):
        """Run one child in its own process group and reap only that group."""
        logs = self.out / "logs"
        logs.mkdir(parents=True, exist_ok=True)
        stdout_path = logs / (label + ".stdout.log")
        stderr_path = logs / (label + ".stderr.log")
        before = resource.getrusage(resource.RUSAGE_CHILDREN) if sample_cpu else None
        started = time.monotonic()
        timed_out = False
        try:
            with open(stdout_path, "wb") as out_handle, open(stderr_path, "wb") as err_handle:
                proc = subprocess.Popen(
                    [str(item) for item in argv],
                    cwd=str(cwd),
                    env=env,
                    stdin=subprocess.DEVNULL,
                    stdout=out_handle,
                    stderr=err_handle,
                    start_new_session=True,
                    close_fds=True,
                )
                try:
                    rc = proc.wait(timeout=timeout)
                except subprocess.TimeoutExpired:
                    timed_out = True
                    try:
                        os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    except OSError:
                        try:
                            proc.kill()
                        except OSError:
                            pass
                    rc = proc.wait()
        except OSError as exc:
            raise Failure(stage or "tools", "cannot spawn %s: %s" % (label, exc))
        duration = time.monotonic() - started
        after = resource.getrusage(resource.RUSAGE_CHILDREN) if sample_cpu else None
        record = {
            "argv": [str(item) for item in argv],
            "cwd": str(cwd),
            "rc": rc,
            "timed_out": timed_out,
            "duration_seconds": round(duration, 6),
            "stdout_log": str(stdout_path.resolve()),
            "stderr_log": str(stderr_path.resolve()),
        }
        if sample_cpu and before is not None and after is not None:
            user = after.ru_utime - before.ru_utime
            system = after.ru_stime - before.ru_stime
            record["cpu"] = {
                "user_seconds": round(user, 6),
                "system_seconds": round(system, 6),
                "total_seconds": round(user + system, 6),
                "scope": "whole child lifetime incl. VM startup; NOT steady-state throughput",
            }
        return record

    # ---------------------------------------------------------------- freeze
    def freeze(self):
        self.set_stage("freeze", "running", "")
        source_root = self.out / "build" / "src"
        shared_dir = source_root / "shared"
        shared_dir.mkdir(parents=True, exist_ok=True)

        shared_meta = {}
        shared_bytes = {}
        for name in SHARED_NAMES:
            data = git_blob(self.refs["shared_resolved"], SRC_REL / name)
            ensure_source_bytes(data, "shared " + name)
            digest = write_frozen(shared_dir / name, data, "shared " + name)
            self.frozen.append((shared_dir / name, digest, "shared:" + name))
            shared_bytes[name] = data
            shared_meta[name] = {
                "ref": self.refs["shared_resolved"],
                "git_path": (SRC_REL / name).as_posix(),
                "frozen_path": str((shared_dir / name).resolve()),
                "sha256": digest,
            }
        self._check_source_dir(shared_dir, SHARED_NAMES)

        sides_meta = {}
        side_bytes = {}
        for side in ("oracle", "candidate"):
            side_dir = source_root / side
            side_dir.mkdir(parents=True, exist_ok=True)
            for name in SHARED_NAMES:
                digest = write_frozen(side_dir / name, shared_bytes[name], "%s %s" % (side, name))
                self.frozen.append((side_dir / name, digest, "%s:%s" % (side, name)))
            row_meta = self._freeze_row(side, side_dir)
            self._check_source_dir(side_dir, SOURCE_NAMES)
            sides_meta[side] = {
                "dir": str(side_dir.resolve()),
                "ref": self.refs[side + "_resolved"],
                "TerminalRow.java": row_meta,
                "shared": {name: shared_meta[name]["sha256"] for name in SHARED_NAMES},
            }
            side_bytes[side] = {
                name: (side_dir / name).read_bytes() for name in SOURCE_NAMES
            }
        self.sources = {
            "shared": {
                "ref_input": self.refs["shared_input"],
                "ref": self.refs["shared_resolved"],
                "files": shared_meta,
            },
            "oracle": sides_meta["oracle"],
            "candidate": sides_meta["candidate"],
        }
        self._freeze_driver()
        self.set_stage("freeze", "ok")

    def _freeze_row(self, side, side_dir):
        if side == "candidate" and self.args.candidate_row:
            requested = Path(self.args.candidate_row).expanduser()
            if not requested.is_file():
                raise Failure("freeze", "--candidate-row is not a regular file: %s" % requested)
            resolved = requested.resolve()
            first = resolved.stat()
            data = resolved.read_bytes()
            second = resolved.stat()
            if (first.st_size, first.st_mtime_ns) != (second.st_size, second.st_mtime_ns):
                raise Failure("freeze", "--candidate-row changed while being read: %s" % resolved)
            ensure_source_bytes(data, "candidate row override")
            digest = sha_bytes(data)
            frozen_path = side_dir / ROW_NAME
            frozen_digest = write_frozen(frozen_path, data, "candidate TerminalRow override")
            self.frozen.append((frozen_path, frozen_digest, "candidate:TerminalRow.java"))
            return {
                "ref": self.refs["candidate_resolved"],
                "override_path": str(resolved),
                "sha256": digest,
                "frozen_path": str(frozen_path.resolve()),
                "frozen_sha256": frozen_digest,
                "git_path": None,
            }
        data = git_blob(self.refs[side + "_resolved"], SRC_REL / ROW_NAME)
        ensure_source_bytes(data, side + " TerminalRow")
        digest = write_frozen(side_dir / ROW_NAME, data, side + " TerminalRow")
        self.frozen.append((side_dir / ROW_NAME, digest, side + ":TerminalRow.java"))
        return {
            "ref": self.refs[side + "_resolved"],
            "git_path": (SRC_REL / ROW_NAME).as_posix(),
            "frozen_path": str((side_dir / ROW_NAME).resolve()),
            "sha256": digest,
        }

    def _freeze_driver(self):
        requested = Path(self.args.driver_source).expanduser()
        if not requested.is_file():
            raise Failure(
                "freeze",
                "driver source not found: %s (the Java workline must provide %s)"
                % (requested, " or ".join(str(candidate) for candidate in DRIVER_REL_CANDIDATES)),
            )
        resolved = requested.resolve()
        data = resolved.read_bytes()
        ensure_source_bytes(data, "driver")
        text = data.decode("utf-8")
        if not re.search(r"\bpackage\s+com\.termux\.terminal\s*;", text):
            raise Failure("freeze", "driver does not declare package com.termux.terminal: %s" % resolved)
        if not re.search(r"\bclass\s+LocalDiffProbe\b", text):
            raise Failure("freeze", "driver does not declare class LocalDiffProbe: %s" % resolved)
        frozen = self.out / "build" / "src" / "driver" / "LocalDiffProbe.java"
        digest = write_frozen(frozen, data, "driver")
        self.frozen.append((frozen, digest, "driver:LocalDiffProbe.java"))
        self.driver = {
            "requested_path": str(requested),
            "resolved_path": str(resolved),
            "frozen_path": str(frozen.resolve()),
            "sha256": digest,
            "main_class": DRIVER_CLASS,
            "list": None,
        }

    def _check_source_dir(self, directory, expected_names):
        entries = sorted(path.name for path in Path(directory).iterdir())
        if entries != sorted(expected_names):
            raise Failure(
                "freeze",
                "source closure in %s is %s, expected exactly %s"
                % (directory, entries, sorted(expected_names)),
            )

    def verify_frozen_hashes(self):
        for path, expected, role in self.frozen:
            try:
                got = sha_file(path)
            except OSError as exc:
                raise Failure("freeze", "frozen %s is unreadable: %s" % (role, exc))
            if got != expected:
                raise Failure("freeze", "frozen %s changed during build: %s != %s" % (role, got, expected))
        if self.args.candidate_row:
            requested = Path(self.args.candidate_row).expanduser().resolve()
            try:
                current = sha_file(requested)
            except OSError as exc:
                raise Failure("freeze", "--candidate-row became unreadable: %s" % exc)
            recorded = self.sources["candidate"]["TerminalRow.java"]["sha256"]
            if current != recorded:
                raise Failure(
                    "freeze",
                    "--candidate-row changed after freeze: %s != %s" % (current, recorded),
                )

    # ---------------------------------------------------------------- build
    def compile_and_dex(self):
        self.set_stage("compile", "running", "")
        for side in ("oracle", "candidate"):
            self._compile_side(side)
        self.verify_frozen_hashes()
        self.set_stage("compile", "ok")

        self.set_stage("dex", "running", "")
        for side in ("oracle", "candidate"):
            self._dex_side(side)
        self.verify_frozen_hashes()
        self.set_stage("dex", "ok")

    def _compile_side(self, side):
        side_dir = Path(self.sources[side]["dir"])
        classes = self.out / "build" / side / "classes"
        classes.mkdir(parents=True, exist_ok=True)
        jar_path = self.out / "build" / side / (side + ".jar")
        driver = Path(self.driver["frozen_path"])
        sources = [str(driver)] + [str(side_dir / name) for name in SOURCE_NAMES]
        argv = [
            self.tools["javac"]["path"],
            "-encoding",
            "UTF-8",
            "-nowarn",
            "-proc:none",
            "-source",
            "8",
            "-target",
            "8",
            "-Xlint:-options",
            "-classpath",
            self.tools["android_jar"]["path"],
            "-sourcepath",
            "",
            "-implicit:none",
            "-d",
            str(classes),
        ] + sources
        env, env_record = self.child_env("compile-" + side)
        rec = self.spawn("build-%s-javac" % side, argv, self.out, env, self.args.build_timeout, stage="compile")
        if rec["rc"] != 0 or rec["timed_out"]:
            raise Failure(
                "compile",
                "javac %s failed rc=%s timed_out=%s; log=%s"
                % (side, rec["rc"], rec["timed_out"], rec["stderr_log"]),
            )
        self._validate_compiled_classes(classes, side)

        jar_argv = [
            self.tools["jar"]["path"],
            "--create",
            "--file",
            str(jar_path),
            "-C",
            str(classes),
            ".",
        ]
        jar_rec = self.spawn("build-%s-jar" % side, jar_argv, self.out, env, self.args.build_timeout, stage="compile")
        if jar_rec["rc"] != 0 or jar_rec["timed_out"]:
            raise Failure("compile", "jar %s failed rc=%s" % (side, jar_rec["rc"]))
        os.chmod(jar_path, 0o444)
        jar_classes = self._validate_jar(jar_path, side)
        self.sides[side] = {
            "classes_dir": str(classes.resolve()),
            "jar": str(jar_path.resolve()),
            "jar_sha256": sha_file(jar_path),
            "jar_classes": sorted(jar_classes),
            "javac_argv": argv,
            "javac_env": env_record,
            "javac_log": {"stdout": rec["stdout_log"], "stderr": rec["stderr_log"]},
            "jar_argv": jar_argv,
            "jar_log": {"stdout": jar_rec["stdout_log"], "stderr": jar_rec["stderr_log"]},
        }

    def _validate_compiled_classes(self, classes, side):
        files = [path for path in Path(classes).rglob("*") if path.is_file()]
        if not files:
            raise Failure("compile", "javac produced no class files for %s" % side)
        seen = set()
        for path in files:
            rel = path.relative_to(classes).as_posix()
            if not rel.endswith(".class"):
                raise Failure("compile", "unexpected non-class output %s for %s" % (rel, side))
            name = rel[:-6].replace("/", ".")
            if not java_name_allowed(name):
                raise Failure("compile", "source closure leaked class %s for %s" % (name, side))
            seen.add(name)
        for required in REQUIRED_JAVA_CLASSES:
            if required not in seen:
                raise Failure("compile", "missing expected class %s for %s" % (required, side))
        return seen

    def _validate_jar(self, jar_path, side):
        try:
            with zipfile.ZipFile(jar_path) as archive:
                names = archive.namelist()
        except zipfile.BadZipFile as exc:
            raise Failure("compile", "bad jar for %s: %s" % (side, exc))
        classes = set()
        for name in names:
            if name.endswith("/"):
                continue  # jar directory entry
            if name == "META-INF/MANIFEST.MF":
                continue
            if not name.endswith(".class"):
                raise Failure("compile", "jar for %s contains non-class entry %r" % (side, name))
            java_name = name[:-6].replace("/", ".")
            if not java_name_allowed(java_name):
                raise Failure("compile", "jar for %s leaked class %s" % (side, java_name))
            classes.add(java_name)
        for required in REQUIRED_JAVA_CLASSES:
            if required not in classes:
                raise Failure("compile", "jar for %s missing %s" % (side, required))
        return classes

    def _dex_side(self, side):
        jar_path = Path(self.sides[side]["jar"])
        dex_dir = self.out / "build" / side / "dex"
        dex_dir.mkdir(parents=True, exist_ok=True)
        argv = [
            self.tools["java"]["path"],
            "-Djava.io.tmpdir=" + str(self.out / "build" / "tmp" / ("dex-" + side)),
            "-cp",
            self.tools["d8_jar"]["path"],
            "com.android.tools.r8.D8",
            "--min-api",
            "27",
            "--lib",
            self.tools["android_jar"]["path"],
            "--output",
            str(dex_dir),
            str(jar_path),
        ]
        env, env_record = self.child_env("dex-" + side)
        rec = self.spawn("build-%s-d8" % side, argv, self.out, env, self.args.build_timeout, stage="dex")
        if rec["rc"] != 0 or rec["timed_out"]:
            raise Failure(
                "dex",
                "D8 %s failed rc=%s timed_out=%s; log=%s"
                % (side, rec["rc"], rec["timed_out"], rec["stderr_log"]),
            )
        dexes = sorted(dex_dir.glob("*.dex"))
        if [path.name for path in dexes] != ["classes.dex"]:
            raise Failure("dex", "D8 for %s produced %s, expected only classes.dex" % (side, [p.name for p in dexes]))
        dex = dexes[0]
        os.chmod(dex, 0o444)
        declared = dex_declared_classes(dex)
        if not declared:
            raise Failure("dex", "DEX for %s declares no classes" % side)
        for descriptor in declared:
            if not class_descriptor_allowed(descriptor):
                raise Failure("dex", "DEX for %s contains forbidden class %s" % (side, descriptor))
        for required in REQUIRED_DEX_CLASSES:
            if required not in declared:
                raise Failure("dex", "DEX for %s missing %s" % (side, required))
        self.sides[side].update(
            {
                "dex": str(dex.resolve()),
                "dex_sha256": sha_file(dex),
                "dex_classes": sorted(declared),
                "d8_argv": argv,
                "d8_env": env_record,
                "d8_log": {"stdout": rec["stdout_log"], "stderr": rec["stderr_log"]},
            }
        )

    # ---------------------------------------------------------------- list
    def list_check(self):
        self.set_stage("list", "running", "")
        for side in ("oracle", "candidate"):
            jar = self.sides[side]["jar"]
            run_dir = self.out / "run" / ("list-" + side)
            run_dir.mkdir(parents=True, exist_ok=True)
            (run_dir / "tmp").mkdir(exist_ok=True)
            env, env_record = self.child_env("list-" + side)
            argv = [
                self.tools["java"]["path"],
                "-Djava.io.tmpdir=" + str(run_dir / "tmp"),
                "-cp",
                jar,
                DRIVER_CLASS,
                "--list",
            ]
            rec = self.spawn("list-" + side, argv, run_dir, env, self.args.run_timeout, stage="list")
            stdout_path = Path(rec["stdout_log"])
            text = stdout_path.read_text("utf-8", "replace") if stdout_path.is_file() else ""
            ok, ids, errors = validate_listing(text)
            rec.update(
                {
                    "cmd_ok": rec["rc"] == 0 and not rec["timed_out"],
                    "ids": ids,
                    "errors": errors,
                    "env": env_record,
                }
            )
            self.driver.setdefault("list_by_side", {})[side] = rec
            if not rec["cmd_ok"]:
                raise Failure(
                    "list",
                    "driver --list failed for %s rc=%s timed_out=%s; log=%s"
                    % (side, rec["rc"], rec["timed_out"], rec["stdout_log"]),
                )
            if not ok:
                raise Failure("list", "invalid --list for %s: %s" % (side, "; ".join(errors)))
        self.driver["list"] = list(self.driver["list_by_side"]["oracle"]["ids"])
        self.set_stage("list", "ok")

    # ---------------------------------------------------------------- ART
    def art_preflight(self):
        """Validate the explicit bare-ART boot recipe; never rely on ambient env."""
        missing = [path for path in ART_BOOT_JARS if not Path(path).is_file()]
        if missing:
            raise ArtBlocked("bare-ART boot jars are missing: %s" % missing)
        bootclasspath = ":".join(ART_BOOT_JARS)
        boot_jars = []
        for path in ART_BOOT_JARS:
            boot_jars.append({"path": path, "sha256": sha_file(path)})
        self.art.update(
            {
                "bootclasspath": bootclasspath,
                "bootclasspath_sha256": sha_bytes(bootclasspath.encode("utf-8")),
                "boot_jars": boot_jars,
                "bootclasspath_members": len(ART_BOOT_JARS),
                "binary": self.tools["dalvikvm"]["path"],
                "binary_sha256": self.tools["dalvikvm"]["sha256"],
                "preflight": "ok",
                "argv_policy": "dalvikvm64 -Xallowinmemorycompilation -Xbootclasspath:<explicit> "
                "-Xusejit:false -Xnoimage-dex2oat -Djava.io.tmpdir=<out>/tmp -cp <side>/classes.dex "
                + DRIVER_CLASS,
                "environment_findings": [
                    "ambient BOOTCLASSPATH without an explicit -Xbootclasspath aborted (rc=-6, no stdout/stderr) on this ROM",
                    "the 9-member native baseline must include core-icu4j and framework-graphics",
                    "conscrypt.jar is added so MessageDigest/SHA-256 can initialize JCA providers",
                    "-Xallowinmemorycompilation is required when no boot image is used",
                    "BOOTCLASSPATH and DEX2OATBOOTCLASSPATH are removed from the ART child env",
                    "ANDROID_DATA is redirected to a writable, exclusive directory with dalvik-cache/",
                    "LD_PRELOAD and LD_LIBRARY_PATH are removed",
                    "-Djava.io.tmpdir points below the evidence directory",
                ],
            }
        )

    # ---------------------------------------------------------------- runs
    def run_runtime(self, runtime):
        stage = "run_" + runtime
        self.set_stage(stage, "running", "")
        if runtime == "art":
            try:
                self.art_preflight()
            except ArtBlocked as exc:
                self.blocked(stage, str(exc))
                self.art["preflight"] = "blocked: %s" % exc
                return
        all_ok = True
        for side in ("oracle", "candidate"):
            key = "%s-%s" % (runtime, side)
            try:
                rec = self._execute_run(runtime, side)
            except Failure as exc:
                all_ok = False
                self.errors.append({"stage": stage, "message": "%s: %s" % (key, exc.message)})
                self.runs[key] = {
                    "runtime": runtime,
                    "side": side,
                    "ok": False,
                    "errors": [exc.message],
                }
                continue
            self.runs[key] = rec
            if not rec["ok"]:
                all_ok = False
                self.errors.append(
                    {
                        "stage": stage,
                        "message": "%s rejected: %s" % (key, "; ".join(rec.get("parse", {}).get("errors", []))),
                    }
                )
        if all_ok:
            self.set_stage(stage, "ok")
        else:
            self.set_stage(stage, "failed", "one or more sides rejected; see runs")

    def _execute_run(self, runtime, side):
        run_dir = self.out / "run" / ("%s-%s" % (runtime, side))
        run_dir.mkdir(parents=True, exist_ok=True)
        (run_dir / "tmp").mkdir(exist_ok=True)
        (run_dir / "home").mkdir(exist_ok=True)
        env, env_record = self.child_env("%s-%s" % (runtime, side), runtime=runtime, run_dir=run_dir)
        if runtime == "jvm":
            argv = [
                self.tools["java"]["path"],
                "-Djava.io.tmpdir=" + str(run_dir / "tmp"),
                "-cp",
                self.sides[side]["jar"],
                DRIVER_CLASS,
            ]
        elif runtime == "art":
            bootclasspath = self.art.get("bootclasspath") or ":".join(ART_BOOT_JARS)
            argv = [
                self.tools["dalvikvm"]["path"],
                "-Xallowinmemorycompilation",
                "-Xbootclasspath:" + bootclasspath,
                "-Xusejit:false",
                "-Xnoimage-dex2oat",
                "-Djava.io.tmpdir=" + str(run_dir / "tmp"),
                "-cp",
                self.sides[side]["dex"],
                DRIVER_CLASS,
            ]
        else:
            raise Failure("runs", "unknown runtime %r" % runtime)

        label = "run-%s-%s" % (runtime, side)
        rec = self.spawn(label, argv, run_dir, env, self.args.run_timeout, sample_cpu=True, stage="run_" + runtime)
        stdout_path = Path(rec["stdout_log"])
        text = stdout_path.read_text("utf-8", "replace") if stdout_path.is_file() else ""
        parsed = parse_protocol(
            text,
            ROSTER,
            rc=rec["rc"],
            timed_out=rec["timed_out"],
            expected_runtime=runtime,
        )
        rec.update(
            {
                "runtime": runtime,
                "side": side,
                "env": env_record,
                "parse": parsed,
                "checks": parsed.get("checks"),
                "digests": {
                    case["id"]: case.get("digest")
                    for case in parsed.get("cases", [])
                    if case.get("status") == "PASS"
                },
                "ok": bool(parsed["ok"]),
            }
        )
        if runtime == "art":
            cache_root = Path(env_record["ANDROID_DATA"]) / "dalvik-cache"
            cache_files = []
            if cache_root.is_dir():
                cache_files = sorted(
                    str(path.relative_to(cache_root)) for path in cache_root.rglob("*") if path.is_file()
                )
            rec["android_data"] = env_record["ANDROID_DATA"]
            rec["dalvik_cache_files"] = cache_files
        return rec

    # ---------------------------------------------------------------- compare
    def compare(self):
        self.set_stage("compare", "running", "")
        mismatches = 0
        runtimes = list(self.args.runtime_list)
        for runtime in runtimes:
            left = self.runs.get("%s-oracle" % runtime, {})
            right = self.runs.get("%s-candidate" % runtime, {})
            left_ok = bool(left.get("ok"))
            right_ok = bool(right.get("ok"))
            if not (left_ok and right_ok):
                self.comparisons[runtime] = {
                    "ok": False,
                    "skipped": True,
                    "reason": "one or both sides did not produce a valid run",
                }
                continue
            comparison = compare_digests(
                case_digest_map(left.get("parse")),
                case_digest_map(right.get("parse")),
                ROSTER,
            )
            comparison["left"] = "%s/oracle" % runtime
            comparison["right"] = "%s/candidate" % runtime
            self.comparisons[runtime] = comparison
            mismatches += len(comparison["mismatches"])
            if not comparison["ok"]:
                self.errors.append(
                    {
                        "stage": "compare",
                        "message": "%s oracle vs candidate mismatch: %s"
                        % (runtime, comparison["mismatches"] or comparison["missing"]),
                    }
                )

        if set(runtimes) == {"jvm", "art"}:
            for side in ("oracle", "candidate"):
                jvm = self.runs.get("jvm-" + side, {})
                art = self.runs.get("art-" + side, {})
                key = "jvm_vs_art_%s" % side
                if not (jvm.get("ok") and art.get("ok")):
                    self.comparisons[key] = {
                        "ok": False,
                        "skipped": True,
                        "reason": "one or both runtimes unavailable",
                    }
                    continue
                comparison = compare_digests(
                    case_digest_map(jvm.get("parse")),
                    case_digest_map(art.get("parse")),
                    ROSTER,
                )
                comparison["left"] = "jvm/" + side
                comparison["right"] = "art/" + side
                self.comparisons[key] = comparison
                mismatches += len(comparison["mismatches"])
                if not comparison["ok"]:
                    self.errors.append(
                        {
                            "stage": "compare",
                            "message": "cross-runtime %s mismatch: %s"
                            % (side, comparison["mismatches"] or comparison["missing"]),
                        }
                    )
        self._mismatch_total = mismatches
        if self.errors and any(error["stage"] == "compare" for error in self.errors):
            self.set_stage("compare", "failed", "digest mismatch or missing comparison input")
        else:
            self.set_stage("compare", "ok")

    # ---------------------------------------------------------------- report
    def _counts(self):
        expected_runs = 2 * len(self.args.runtime_list)
        expected_cases = len(ROSTER) * expected_runs
        executed_cases = 0
        passed_cases = 0
        failed_cases = 0
        rejected_runs = 0
        for record in self.runs.values():
            parsed = record.get("parse") or {}
            cases = parsed.get("cases") or []
            executed_cases += len(cases)
            passed_cases += sum(1 for case in cases if case.get("status") == "PASS")
            failed_cases += sum(1 for case in cases if case.get("status") == "FAIL")
            if not record.get("ok"):
                rejected_runs += 1
        missing_cases = max(0, expected_cases - executed_cases)
        return {
            "expected_runs": expected_runs,
            "expected_cases": expected_cases,
            "executed_cases": executed_cases,
            "passed_cases": passed_cases,
            "failed_cases": failed_cases,
            "missing_cases": missing_cases,
            "rejected_runs": rejected_runs,
            "digest_mismatches": getattr(self, "_mismatch_total", 0),
        }

    def overall_status(self):
        counts = self._counts()
        if self.errors:
            return "FAIL"
        if counts["expected_cases"] <= 0:
            return "FAIL"
        if counts["executed_cases"] != counts["expected_cases"]:
            return "FAIL"
        if counts["failed_cases"] or counts["missing_cases"] or counts["rejected_runs"]:
            return "FAIL"
        if counts["digest_mismatches"]:
            return "FAIL"
        for runtime in self.args.runtime_list:
            if not self.comparisons.get(runtime, {}).get("ok"):
                return "FAIL"
        if set(self.args.runtime_list) == {"jvm", "art"}:
            for side in ("oracle", "candidate"):
                if not self.comparisons.get("jvm_vs_art_" + side, {}).get("ok"):
                    return "FAIL"
        for name, stage in self.stages.items():
            if name == "report":
                continue
            if stage["status"] not in ("ok", "skipped"):
                return "FAIL"
        return "PASS"

    def build_report(self):
        status = self.overall_status()
        return {
            "schema": 1,
            "status": status,
            "started_at": self.started_at,
            "finished_at": self.finished_at,
            "uid": os.getuid(),
            "euid": os.geteuid(),
            "pid": os.getpid(),
            "argv": sys.argv,
            "cwd": os.getcwd(),
            "repo": str(REPO),
            "out": str(self.out),
            "python": sys.version.splitlines()[0],
            "host": {
                "platform": platform.platform(),
                "machine": platform.machine(),
                "release": platform.release(),
            },
            "inputs": {
                "runtime": self.args.runtime,
                "runtime_list": list(self.args.runtime_list),
                "shared_ref": self.refs.get("shared_input"),
                "oracle_ref": self.refs.get("oracle_input"),
                "candidate_ref": self.refs.get("candidate_input"),
                "candidate_row": self.args.candidate_row,
                "driver_source": self.args.driver_source,
            },
            "runtime": self.args.runtime,
            "runtime_list": list(self.args.runtime_list),
            "refs": {
                "shared": {
                    "input": self.refs.get("shared_input"),
                    "resolved": self.refs.get("shared_resolved"),
                },
                "oracle": {
                    "input": self.refs.get("oracle_input"),
                    "resolved": self.refs.get("oracle_resolved"),
                },
                "candidate": {
                    "input": self.refs.get("candidate_input"),
                    "resolved": self.refs.get("candidate_resolved"),
                },
            },
            "authorization": {
                "art_authorized": bool(self.args.authorize_local_art),
                "mechanism": "--authorize-local-art",
            },
            "tools": self.tools,
            "driver": self.driver,
            "sources": self.sources,
            "sides": self.sides,
            "art": self.art,
            "runs": self.runs,
            "comparisons": self.comparisons,
            "counts": self._counts(),
            "stages": self.stages,
            "errors": self.errors,
        }

    def finalize(self):
        self.finished_at = utc_now()
        self.set_stage("report", "running", "")
        report = self.build_report()
        report_path = self.out / "report.json"
        tmp = self.out / ("report.json.tmp.%d" % os.getpid())
        text = json.dumps(report, indent=2, sort_keys=False) + "\n"
        tmp.write_text(text, encoding="utf-8")
        os.replace(tmp, report_path)
        self.report_path = str(report_path)
        self.set_stage("report", "ok")
        # Rewrite once so the report contains its own successful report stage.
        report = self.build_report()
        tmp.write_text(json.dumps(report, indent=2, sort_keys=False) + "\n", encoding="utf-8")
        os.replace(tmp, report_path)
        return report

    # ---------------------------------------------------------------- driver
    def execute(self):
        terminal_status = "FAIL"
        try:
            try:
                self.discover_tools()
            except Failure as exc:
                self.fail(exc.stage, exc.message)
                raise
            try:
                self.freeze()
            except Failure as exc:
                self.fail(exc.stage, exc.message)
                raise
            try:
                self.compile_and_dex()
            except Failure as exc:
                self.fail(exc.stage, exc.message)
                raise
            try:
                self.list_check()
            except Failure as exc:
                self.fail(exc.stage, exc.message)
                raise

            for runtime in self.args.runtime_list:
                self.run_runtime(runtime)
            for runtime in ("jvm", "art"):
                stage = "run_" + runtime
                if runtime not in self.args.runtime_list and self.stages[stage]["status"] == "pending":
                    self.set_stage(stage, "skipped", "runtime not requested")
            self.compare()
        except Failure:
            for name in self._stage_order:
                if name == "report":
                    continue
                if self.stages[name]["status"] == "pending":
                    self.blocked(name, "upstream stage failed")
        except Exception as exc:  # defensive: never claim a pass after a crash
            self.errors.append(
                {"stage": "internal", "message": "%s\n%s" % (exc, traceback.format_exc())}
            )
        try:
            report = self.finalize()
            terminal_status = report["status"]
        except Exception as exc:
            self.errors.append({"stage": "report", "message": str(exc)})
            print("ERROR: cannot write report.json: %s" % exc, file=sys.stderr)
            terminal_status = "FAIL"
        return 0 if terminal_status == "PASS" else 1


def default_driver_source():
    for relative in DRIVER_REL_CANDIDATES:
        path = HERE / relative
        if path.is_file():
            return str(path)
    return str(HERE / DRIVER_REL_CANDIDATES[0])


def parse_args(argv):
    parser = argparse.ArgumentParser(
        description="Local JVM/ART differential runner for Termux TerminalRow.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    parser.add_argument("--shared-ref", default=DEFAULT_SHARED_REF)
    parser.add_argument("--oracle-ref", default=DEFAULT_ORACLE_REF)
    parser.add_argument("--candidate-ref", default=DEFAULT_CANDIDATE_REF)
    parser.add_argument(
        "--candidate-row",
        default=None,
        help="local candidate TerminalRow.java override; hashed before/after freeze (negative controls)",
    )
    parser.add_argument(
        "--driver-source",
        default=default_driver_source(),
        help="LocalDiffProbe.java path (default: auto-detect java/src/... then java/... under tools/local-art-diff)",
    )
    parser.add_argument("--runtime", choices=("jvm", "art", "both"), default="both")
    parser.add_argument("--authorize-local-art", action="store_true")
    parser.add_argument("--out", default=None, help="new or empty evidence directory")
    parser.add_argument("--run-timeout", type=float, default=120.0)
    parser.add_argument("--build-timeout", type=float, default=300.0)
    parser.add_argument("--java", default=None)
    parser.add_argument("--javac", default=None)
    parser.add_argument("--jar", default=None)
    parser.add_argument("--d8-jar", default=os.environ.get("D8_JAR"))
    parser.add_argument("--android-jar", default=os.environ.get("ANDROID_JAR"))
    parser.add_argument("--dalvikvm", default=None)
    args = parser.parse_args(argv)
    args.runtime_list = ["jvm", "art"] if args.runtime == "both" else [args.runtime]
    return args


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    args = parse_args(argv)
    started_at = utc_now()

    if "art" in args.runtime_list and not args.authorize_local_art:
        print(
            "FAIL_CLOSED: ART execution requires explicit --authorize-local-art; "
            "no ART process was started and no evidence directory was created.",
            file=sys.stderr,
        )
        return 2

    if not (REPO / ".git").exists():
        print("ERROR: not inside the expected git worktree: %s" % REPO, file=sys.stderr)
        return 2
    try:
        refs = {
            "shared_input": args.shared_ref,
            "shared_resolved": resolve_commit(args.shared_ref),
            "oracle_input": args.oracle_ref,
            "oracle_resolved": resolve_commit(args.oracle_ref),
            "candidate_input": args.candidate_ref,
            "candidate_resolved": resolve_commit(args.candidate_ref),
        }
    except UsageError as exc:
        print("ERROR: %s" % exc, file=sys.stderr)
        return 2

    try:
        out_dir, created = prepare_out(args.out)
    except UsageError as exc:
        print("ERROR: %s" % exc, file=sys.stderr)
        return 2
    print("EVIDENCE_DIR=%s%s" % (out_dir, "" if created else " (existing empty directory)"), flush=True)

    runner = Runner(args, out_dir, refs, started_at)
    code = runner.execute()
    status = "PASS" if code == 0 else "FAIL"
    print("STATUS=%s" % status, flush=True)
    if runner.report_path:
        print("REPORT=%s" % runner.report_path, flush=True)
    if code == 0:
        counts = runner._counts()
        print(
            "CASES expected=%d executed=%d failed=%d missing=%d mismatches=%d"
            % (
                counts["expected_cases"],
                counts["executed_cases"],
                counts["failed_cases"],
                counts["missing_cases"],
                counts["digest_mismatches"],
            ),
            flush=True,
        )
    else:
        for error in runner.errors[:8]:
            print("ERR[%s] %s" % (error["stage"], error["message"]), file=sys.stderr)
    return code


if __name__ == "__main__":
    sys.exit(main())
