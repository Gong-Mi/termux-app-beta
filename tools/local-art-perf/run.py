#!/usr/bin/env python3
"""Bare-ART cache/throughput harness with an optional root-only perf supervisor.

What it does
------------
1. Extracts the *frozen* terminal-emulator sources plus the two real mailbox
   classes from a pinned git revision with `git show` (never reads the working
   tree), compiles them with javac --release 8, dexes with D8 (min-api 26).
2. Builds a tiny JNI helper for clock_gettime(CLOCK_PROCESS_CPUTIME_ID).
3. Generates a deterministic workload file (fixed bytes + SHA-256).
4. Runs the harness on the bare ART runtime (/apex/com.android.art/bin/dalvikvm64)
   as the calling app UID, with an exclusive ANDROID_DATA / TMPDIR. Optional
   root mode only brokers hardware counters through a native supervisor.

Modes (all serial, never two performance paths at once)
-------------------------------------------------------
  build      compile + dex + JNI only
  calibrate  one bounded A run, one bounded B run, one C cache check
             (default; explicitly labelled formal_measurement=false)
  measure    ABBA + AA placebo blocks for the parent to run after all
             sub-lines are done (formal numbers)

Layers
------
  A  TerminalEmulator.append(byte[], int) only
  B  producer -> real ByteQueue -> real TerminalParserWorker -> real
     TerminalModelFrame -> real terminal-view TerminalRenderMailbox consumer
  C  TerminalScreenSnapshot full-copy vs dirty-journal row reuse, with
     structural copy counts and content/immutability assertions

Timing labels: process_cpu_nanos is process-wide CPU (JNI
CLOCK_PROCESS_CPUTIME_ID, or /proc/self/stat ticks as a labelled fallback).
Every *_nanos_wall field is System.nanoTime() wall clock, including the numbers
copied from production TerminalParserMetrics.

Bound: each measured segment defaults to 1 MiB / 256 frames; calibrate keeps the
whole invocation well under ~30 s of measured work.
"""

import argparse
import hashlib
import json
import os
import random
import shutil
import subprocess
import sys
import time
import tempfile
import signal
import shlex
import statistics
import zipfile

HERE = os.path.dirname(os.path.abspath(__file__))
REPO_DEFAULT = os.path.dirname(os.path.dirname(HERE))
DEFAULT_REV = "HEAD"
DALVIKVM = "/apex/com.android.art/bin/dalvikvm64"
BOOT_JARS = [
    "/apex/com.android.art/javalib/core-oj.jar",
    "/apex/com.android.art/javalib/core-libart.jar",
    "/apex/com.android.art/javalib/okhttp.jar",
    "/apex/com.android.art/javalib/bouncycastle.jar",
    "/apex/com.android.art/javalib/apache-xml.jar",
    "/apex/com.android.i18n/javalib/core-icu4j.jar",
    "/system/framework/framework.jar",
    "/system/framework/framework-graphics.jar",
    "/system/framework/ext.jar",
]
TERMINAL_DIR = "terminal-emulator/src/main/java/com/termux/terminal"
MAILBOX_FILES = [
    "terminal-view/src/main/java/com/termux/view/TerminalRenderMailbox.java",
    "terminal-view/src/main/java/com/termux/view/RenderFrameMetrics.java",
]


# --------------------------------------------------------------------- helpers

def run(cmd, cwd=None, timeout=600, env=None):
    started = time.time()
    proc = subprocess.Popen(cmd, cwd=cwd, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                            stdin=subprocess.DEVNULL, start_new_session=True)
    try:
        stdout, stderr = proc.communicate(timeout=timeout)
        rc = proc.returncode
    except subprocess.TimeoutExpired:
        os.killpg(proc.pid, signal.SIGKILL)
        stdout, stderr = proc.communicate()
        rc = -999
    return rc, stdout.decode("utf-8", "replace"), stderr.decode("utf-8", "replace"), time.time() - started


def git(repo, *args):
    rc, out, err, _ = run(["git", "-C", repo] + list(args))
    if rc != 0:
        raise RuntimeError("git %s failed rc=%d: %s" % (" ".join(args), rc, err.strip()[:800]))
    return out


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def find_android_jar():
    sdk = os.environ.get("ANDROID_HOME") or os.path.join(os.path.expanduser("~"), "android-sdk")
    candidates = sorted(
        [os.path.join(sdk, "platforms", d, "android.jar")
         for d in os.listdir(os.path.join(sdk, "platforms")) if d.startswith("android-")],
        key=lambda p: int(p.rsplit("-", 1)[-1].split(".")[0]) if p.rsplit("-", 1)[-1].split(".")[0].isdigit() else -1,
    )
    if not candidates:
        raise SystemExit("android.jar not found under %s/platforms" % sdk)
    return candidates[-1]


def find_d8():
    """Return either an explicit D8 command prefix or a D8 jar path."""
    jar = os.environ.get("D8_JAR")
    if jar:
        jar = os.path.abspath(os.path.expanduser(jar))
        if not os.path.isfile(jar):
            raise SystemExit("D8_JAR does not name a file: " + jar)
        return {"kind": "jar", "path": jar}
    command = os.environ.get("D8")
    if command:
        prefix = shlex.split(command)
        if not prefix or shutil.which(prefix[0]) is None:
            raise SystemExit("D8 command is not executable: " + command)
        return {"kind": "command", "prefix": prefix}
    sdk = os.environ.get("ANDROID_HOME") or os.path.join(os.path.expanduser("~"), "android-sdk")
    builds_root = os.path.join(sdk, "build-tools")
    builds = sorted(os.listdir(builds_root), reverse=True)
    for b in builds:
        jar = os.path.join(builds_root, b, "lib", "d8.jar")
        if os.path.exists(jar):
            return {"kind": "jar", "path": jar}
    raise SystemExit("d8.jar not found under %s/build-tools (set D8 or D8_JAR)" % sdk)


def find_annotation_jar():
    root = os.path.join(os.path.expanduser("~"), ".gradle", "caches", "modules-2", "files-2.1",
                        "androidx.annotation", "annotation")
    if not os.path.isdir(root):
        return None
    for dirpath, _, files in os.walk(root):
        for name in files:
            if name == "annotation-1.3.0.jar" or (name.startswith("annotation-") and name.endswith(".jar")):
                return os.path.join(dirpath, name)
    return None


def find_java_home(javac_cmd=None):
    home = os.environ.get("JAVA_HOME")
    if home and os.path.exists(os.path.join(home, "include", "jni.h")):
        return os.path.abspath(os.path.expanduser(home))
    if javac_cmd:
        javac = shutil.which(javac_cmd[0])
        if javac:
            home = os.path.dirname(os.path.dirname(os.path.realpath(javac)))
            if os.path.exists(os.path.join(home, "include", "jni.h")):
                return home
    raise SystemExit("JAVA_HOME with include/jni.h not found (set JAVA_HOME for the selected JDK)")


def command_prefix(env_name, default, java_home=None):
    configured = os.environ.get(env_name)
    if configured:
        prefix = shlex.split(configured)
    elif java_home and os.path.isfile(os.path.join(java_home, "bin", default)):
        prefix = [os.path.join(java_home, "bin", default)]
    else:
        prefix = [default]
    if not prefix or shutil.which(prefix[0]) is None:
        raise SystemExit("%s command is not executable: %s" % (env_name, configured or prefix))
    return prefix


def ensure_dir(path):
    os.makedirs(path, exist_ok=True)
    return path


# ----------------------------------------------------------------------- build

def extract_sources(repo, rev, gen_dir):
    if os.path.isdir(gen_dir):
        shutil.rmtree(gen_dir)
    ensure_dir(gen_dir)
    paths = []
    for line in git(repo, "ls-tree", "-r", "--name-only", rev, TERMINAL_DIR).splitlines():
        if line.endswith(".java"):
            paths.append(line)
    paths.extend(MAILBOX_FILES)
    for path in paths:
        content = subprocess.run(["git", "-C", repo, "show", "%s:%s" % (rev, path)],
                                 stdout=subprocess.PIPE, stderr=subprocess.PIPE, check=True).stdout
        dest = os.path.join(gen_dir, path)
        ensure_dir(os.path.dirname(dest))
        with open(dest, "wb") as f:
            f.write(content)
    return paths


def dex_jar(dex_path, jar_path):
    with zipfile.ZipFile(jar_path, "w", compression=zipfile.ZIP_STORED) as archive:
        archive.write(dex_path, "classes.dex")
    os.chmod(jar_path, 0o444)
    return jar_path


def d8_prefix(d8_tool, java_cmd):
    if d8_tool["kind"] == "command":
        return list(d8_tool["prefix"])
    return list(java_cmd) + ["-cp", d8_tool["path"], "com.android.tools.r8.D8"]


def build(args):
    build_dir = ensure_dir(args.build_dir)
    gen_dir = ensure_dir(os.path.join(build_dir, "gen"))
    classes_dir = os.path.join(build_dir, "classes")
    dex_dir = ensure_dir(os.path.join(build_dir, "dex"))
    lib_dir = ensure_dir(os.path.join(build_dir, "lib"))
    if os.path.isdir(classes_dir):
        shutil.rmtree(classes_dir)
    ensure_dir(classes_dir)

    android_jar = find_android_jar()
    d8_tool = find_d8()
    annotation_jar = find_annotation_jar()
    javac_cmd = command_prefix("JAVAC", "javac", os.environ.get("JAVA_HOME"))
    java_home = find_java_home(javac_cmd)
    javac_cmd = command_prefix("JAVAC", "javac", java_home)
    java_cmd = command_prefix("JAVA", "java", java_home)
    clang_cmd = command_prefix("CLANG", "clang")

    frozen = extract_sources(args.repo, args.rev, gen_dir)
    java_sources = []
    for dirpath, _, files in os.walk(os.path.join(HERE, "java")):
        for name in files:
            if name.endswith(".java") and name != "ArtCanary.java":
                java_sources.append(os.path.join(dirpath, name))

    cp = android_jar + (os.pathsep + annotation_jar if annotation_jar else "")
    cmd = list(javac_cmd) + ["--release", "8", "-nowarn", "-Xlint:none", "-encoding", "UTF-8",
                             "-cp", cp, "-d", classes_dir]
    cmd += [os.path.join(gen_dir, p) for p in frozen]
    cmd += sorted(java_sources)
    rc, out, err, secs = run(cmd)
    print("BUILD\tjavac\trc=%d\tsecs=%.2f\tsources=%d\tfrozen=%d\tharness=%d"
          % (rc, secs, len(frozen) + len(java_sources), len(frozen), len(java_sources)))
    if rc != 0:
        sys.stderr.write(err[-4000:])
        raise SystemExit("javac failed")

    canary_classes = ensure_dir(os.path.join(build_dir, "canary-classes"))
    canary_dex_dir = ensure_dir(os.path.join(build_dir, "canary-dex"))
    canary_source = os.path.join(HERE, "java", "com", "termux", "terminal", "ArtCanary.java")
    canary_cmd = list(javac_cmd) + ["--release", "8", "-nowarn", "-Xlint:none", "-encoding", "UTF-8",
                                   "-d", canary_classes, canary_source]
    rc, out, err, secs = run(canary_cmd)
    print("BUILD canary-javac rc=%d secs=%.2f" % (rc, secs))
    if rc != 0:
        sys.stderr.write(err[-4000:])
        raise SystemExit("canary javac failed")

    class_files = []
    for dirpath, _, files in os.walk(classes_dir):
        for name in files:
            if name.endswith(".class"):
                class_files.append(os.path.join(dirpath, name))
    class_files.sort()
    dex_cmd = d8_prefix(d8_tool, java_cmd) + ["--min-api", "26", "--lib", android_jar]
    if annotation_jar:
        dex_cmd += ["--lib", annotation_jar]
    dex_cmd += ["--output", dex_dir] + class_files
    rc, out, err, secs = run(dex_cmd)
    print("BUILD d8 rc=%d secs=%.2f classes=%d tool=%s" % (rc, secs, len(class_files), d8_tool))
    if rc != 0:
        sys.stderr.write((err or out)[-4000:])
        raise SystemExit("d8 failed")
    dex = os.path.join(dex_dir, "classes.dex")
    if not os.path.isfile(dex) or os.path.getsize(dex) == 0:
        raise SystemExit("d8 returned without a nonempty classes.dex")
    os.chmod(dex, 0o444)
    jar = dex_jar(dex, os.path.join(build_dir, "classes.jar"))
    print("BUILD dex=%s jar=%s bytes=%d sha256=%s" % (dex, jar, os.path.getsize(dex), sha256(dex)[:16]))

    canary_class = os.path.join(canary_classes, "com", "termux", "terminal", "ArtCanary.class")
    canary_d8_cmd = d8_prefix(d8_tool, java_cmd) + ["--min-api", "26", "--lib", android_jar,
                                                    "--output", canary_dex_dir, canary_class]
    rc, out, err, secs = run(canary_d8_cmd)
    print("BUILD canary-d8 rc=%d secs=%.2f" % (rc, secs))
    if rc != 0:
        sys.stderr.write((err or out)[-4000:])
        raise SystemExit("canary d8 failed")
    canary_dex = os.path.join(canary_dex_dir, "classes.dex")
    if not os.path.isfile(canary_dex) or os.path.getsize(canary_dex) == 0:
        raise SystemExit("D8 returned without a nonempty canary classes.dex")
    os.chmod(canary_dex, 0o444)
    canary_jar = dex_jar(canary_dex, os.path.join(build_dir, "canary.jar"))

    jni_src = os.path.join(HERE, "jni", "art_cpu_clock.c")
    so = os.path.join(lib_dir, "libartcpuclock.so")
    cmd = list(clang_cmd) + ["-shared", "-fPIC", "-O2", "-I", os.path.join(java_home, "include"),
                             "-I", os.path.join(java_home, "include", "linux"), "-o", so, jni_src]
    rc, out, err, secs = run(cmd)
    print("BUILD\tclang\trc=%d\tsecs=%.2f\tso=%s" % (rc, secs, so))
    if rc != 0:
        sys.stderr.write(err[-4000:])
        raise SystemExit("clang failed")
    # Current ART refuses System.load() for writable files, same as the DEX input above.
    os.chmod(so, 0o444)

    supervisor_src = os.path.join(HERE, "jni", "root_perf_supervisor.c")
    supervisor = os.path.join(lib_dir, "root_perf_supervisor")
    cmd = list(clang_cmd) + ["-O2", "-Wall", "-Wextra", "-Werror", "-o", supervisor, supervisor_src]
    rc, out, err, secs = run(cmd)
    print("BUILD\troot-perf-supervisor\trc=%d\tsecs=%.2f\tpath=%s" % (rc, secs, supervisor))
    if rc != 0:
        sys.stderr.write(err[-4000:])
        raise SystemExit("root perf supervisor build failed")

    with open(os.path.join(build_dir, "build.json"), "w") as f:
        json.dump({"repo": args.repo, "rev": args.rev, "frozen_sources": frozen,
                   "android_jar": android_jar, "d8": d8_tool, "annotation_jar": annotation_jar,
                   "java_home": java_home, "javac": javac_cmd, "java": java_cmd, "clang": clang_cmd,
                   "dex": dex, "dex_jar": jar, "dex_sha256": sha256(dex),
                   "canary_jar": canary_jar, "canary_dex_sha256": sha256(canary_dex),
                   "jni_so": so, "jni_so_sha256": sha256(so),
                   "root_perf_supervisor": supervisor,
                   "root_perf_supervisor_sha256": sha256(supervisor),
                   "root_perf_supervisor_source_sha256": sha256(supervisor_src),
                   "frozen_source_sha256": {p: sha256(os.path.join(gen_dir, p)) for p in frozen},
                   "harness_source_sha256": {os.path.relpath(p, HERE): sha256(p) for p in java_sources + [canary_source]},
                   "jni_source_sha256": sha256(jni_src)}, f, indent=2)
    return build_dir


# -------------------------------------------------------------------- workload

def build_workload(total_bytes, seed):
    rnd = random.Random(seed)
    out = bytearray()

    def text(n):
        return "".join(chr(32 + rnd.randrange(95)) for _ in range(n))

    while len(out) < total_bytes:
        roll = rnd.randrange(100)
        if roll < 52:
            piece = (text(rnd.randint(8, 60)) + "\r\n")
        elif roll < 72:
            piece = "\x1b[%dm%s\x1b[0m" % (31 + rnd.randrange(7), text(rnd.randint(4, 24)))
        elif roll < 82:
            piece = "\x1b[%d;%dH%s" % (rnd.randint(1, 24), rnd.randint(1, 80), text(rnd.randint(2, 16)))
        elif roll < 90:
            piece = "\x1b[%d;%dH\x1b[2K%s" % (rnd.randint(1, 24), 1, text(rnd.randint(2, 20)))
        elif roll < 96:
            piece = "".join(chr(0x4E00 + rnd.randrange(200)) for _ in range(rnd.randint(2, 8)))
        else:
            piece = "\r\n"
        encoded = piece.encode("utf-8")
        if len(out) + len(encoded) > total_bytes:
            break
        out += encoded
    out += b" " * (total_bytes - len(out))
    return bytes(out)


def ensure_workload(build_dir, name, total_bytes, seed):
    path = os.path.join(build_dir, name)
    data = build_workload(total_bytes, seed)
    if os.path.exists(path) and os.path.getsize(path) == total_bytes:
        with open(path, "rb") as f:
            if f.read() == data:
                return path, hashlib.sha256(data).hexdigest()
    with open(path, "wb") as f:
        f.write(data)
    return path, hashlib.sha256(data).hexdigest()


# ------------------------------------------------------------------------- run

def art_env(runtime_dir):
    env = {k: v for k, v in os.environ.items()
           if k not in ("LD_PRELOAD", "LD_LIBRARY_PATH", "BOOTCLASSPATH", "DEX2OATBOOTCLASSPATH", "CLASSPATH")}
    android_data = os.path.join(runtime_dir, "ANDROID_DATA")
    tmpdir = os.path.join(runtime_dir, "tmp")
    ensure_dir(os.path.join(android_data, "dalvik-cache", "arm64"))
    ensure_dir(tmpdir)
    env.update({
        "ANDROID_DATA": android_data,
        "ANDROID_ROOT": "/system",
        "ANDROID_ART_ROOT": "/apex/com.android.art",
        "ANDROID_I18N_ROOT": "/apex/com.android.i18n",
        "ANDROID_TZDATA_ROOT": "/apex/com.android.tzdata",
        "TMPDIR": tmpdir,
    })
    return env


def _run_art_stdout_legacy(*_args, **_kwargs):
    raise RuntimeError("stdout-driven ART launch path is disabled; use receipt-based run_art")


def next_runtime_dir(args, build_dir, name):
    number = getattr(args, "_launch_counter", 0)
    args._launch_counter = number + 1
    runtime_dir = os.path.join(build_dir, "runtime", "%s-%04d" % (name, number))
    os.makedirs(runtime_dir, exist_ok=False)
    return runtime_dir


def art_command(args, classpath, main_class, main_args, runtime_dir):
    tmpdir = os.path.join(runtime_dir, "tmp")
    cmd = [DALVIKVM, "-Xnoimage-dex2oat", "-Xallowinmemorycompilation",
           "-Xbootclasspath:" + ":".join(BOOT_JARS),
           "-Djava.io.tmpdir=" + tmpdir, "-cp", classpath, main_class] + list(main_args)
    if not args.jit:
        cmd.insert(1, "-Xusejit:false")
    return cmd


def root_art_invocation(args, art_cmd, runtime_dir):
    remote_dir = "/data/local/tmp/termux-art-perf-%d-%d" % (os.getpid(), args._launch_counter)
    remote = remote_dir + "/root_perf_supervisor"
    local = os.path.join(args.build_dir, "lib", "root_perf_supervisor")
    env = art_env(runtime_dir)
    env["HOME"] = os.path.join(runtime_dir, "tmp")
    prefix = ("/system/bin/mkdir -m 755 %s && /system/bin/toybox cp %s %s && "
              "/system/bin/chmod 755 %s && " %
              (shlex.quote(remote_dir), shlex.quote(local), shlex.quote(remote), shlex.quote(remote)))
    command = [shlex.quote(remote), "--uid", str(os.getuid()), "--cpu", str(args.perf_cpu),
               "--timeout", str(max(2, args.timeout - 5))]
    for key in ("ANDROID_DATA", "ANDROID_ROOT", "ANDROID_ART_ROOT", "ANDROID_I18N_ROOT",
                "ANDROID_TZDATA_ROOT", "TMPDIR", "HOME"):
        command += ["--env", shlex.quote(key + "=" + env[key])]
    command.append("--")
    command += [shlex.quote(x) for x in art_cmd]
    shell = prefix + " ".join(command)
    return ["su", "-c", shell], remote_dir


def parse_root_supervisor(stdout):
    records = [line.split("\t", 1)[1] for line in stdout.splitlines()
               if line.startswith("ROOT_PERF_SUPERVISOR\t")]
    if len(records) != 1:
        raise ValueError("root ART launch did not emit exactly one supervisor identity receipt")
    return json.loads(records[0])


def cleanup_root_supervisor(remote_dir):
    remote = remote_dir + "/root_perf_supervisor"
    return run(["su", "-c", "/system/bin/rm -f %s; /system/bin/rmdir %s" %
                (shlex.quote(remote), shlex.quote(remote_dir))], timeout=30)


def read_json_receipt(path):
    try:
        with open(path, encoding="utf-8") as f:
            lines = f.read().splitlines()
    except OSError:
        return None, 0
    records = [line[len("RESULT_JSON\t"):] for line in lines if line.startswith("RESULT_JSON\t")]
    if len(records) != 1:
        return None, len(records)
    try:
        return json.loads(records[0]), 1
    except json.JSONDecodeError:
        return None, 1


def run_art(args, build_dir, harness_args, timeout):
    runtime_dir = next_runtime_dir(args, build_dir, "run")
    receipt_dir = ensure_dir(os.path.join(build_dir, "receipts"))
    receipt = os.path.join(receipt_dir, "run-%04d.txt" % (args._launch_counter - 1))
    launch_paranoid = read_perf_event_paranoid()
    paranoid_arg = str(launch_paranoid if launch_paranoid is not None else -9223372036854775808)
    cmd = art_command(args, os.path.join(build_dir, "classes.jar"),
                      "com.termux.terminal.LocalArtPerf",
                      list(harness_args) + ["perfParanoid=" + paranoid_arg, "receipt=" + receipt], runtime_dir)
    art_argv = list(cmd)
    remote_dir = None
    if args.root_perf:
        cmd, remote_dir = root_art_invocation(args, cmd, runtime_dir)
    try:
        rc, out, err, secs = run(cmd, timeout=timeout, env=art_env(runtime_dir))
    finally:
        cleanup_rc = 0 if remote_dir is None else cleanup_root_supervisor(remote_dir)[0]
    result, result_count = read_json_receipt(receipt)
    android_data = os.path.join(runtime_dir, "ANDROID_DATA")
    dalvik_cache = os.path.join(android_data, "dalvik-cache")
    tmpdir = os.path.join(runtime_dir, "tmp")
    rec = {"rc": rc, "secs": secs, "result": result, "result_count": result_count,
           "stdout": out.splitlines(), "stdout_raw": out, "stderr_raw": err,
           "stderr_tail": err.strip()[-2000:], "argv": cmd, "art_argv": art_argv,
           "receipt_path": receipt,
           "runtime_dir": runtime_dir, "android_data": android_data, "dalvik_cache": dalvik_cache,
           "tmpdir": tmpdir, "java_io_tmpdir": tmpdir, "ld_preload_inherited": False,
           "uid": os.getuid(), "cleanup_rc": cleanup_rc,
           "perf_event_paranoid": result.get("perf_event_paranoid") if isinstance(result, dict) else None}
    if args.root_perf:
        rec["root_supervisor"] = parse_root_supervisor(out)
    return rec


def run_canary(args, build_dir):
    runtime_dir = next_runtime_dir(args, build_dir, "canary")
    receipt_dir = ensure_dir(os.path.join(build_dir, "receipts"))
    receipt = os.path.join(receipt_dir, "canary-%04d.txt" % (args._launch_counter - 1))
    cmd = art_command(args, os.path.join(build_dir, "canary.jar"),
                      "com.termux.terminal.ArtCanary", ["receipt=" + receipt], runtime_dir)
    art_argv = list(cmd)
    remote_dir = None
    if args.root_perf:
        cmd, remote_dir = root_art_invocation(args, cmd, runtime_dir)
    try:
        rc, out, err, secs = run(cmd, timeout=args.timeout, env=art_env(runtime_dir))
    finally:
        cleanup_rc = 0 if remote_dir is None else cleanup_root_supervisor(remote_dir)[0]
    try:
        with open(receipt, encoding="utf-8") as f:
            text = f.read()
    except OSError:
        text = ""
    if rc != 0 or not text.startswith("TERMUX_ART_CANARY_MAIN_OK\njava=Dalvik "):
        raise SystemExit("ART_STARTUP_FAILURE: canary main marker missing/invalid; rc=%d receipt=%s stderr=%s"
                         % (rc, receipt, err.strip()[-800:]))
    android_data = os.path.join(runtime_dir, "ANDROID_DATA")
    tmpdir = os.path.join(runtime_dir, "tmp")
    rec = {"rc": rc, "secs": secs, "receipt_path": receipt, "receipt": text,
           "stdout_raw": out, "stderr_raw": err, "argv": cmd, "art_argv": art_argv,
           "runtime_dir": runtime_dir, "android_data": android_data,
           "dalvik_cache": os.path.join(android_data, "dalvik-cache"),
           "tmpdir": tmpdir, "java_io_tmpdir": tmpdir, "ld_preload_inherited": False,
           "uid": os.getuid(), "cleanup_rc": cleanup_rc,
           "perf_event_paranoid": read_perf_event_paranoid()}
    if args.root_perf:
        rec["root_supervisor"] = parse_root_supervisor(out)
    return rec


def read_perf_event_paranoid():
    try:
        with open("/proc/sys/kernel/perf_event_paranoid") as f:
            return int(f.read().strip())
    except (OSError, ValueError):
        return None


def _runtime_result(rec):
    if rec.get("rc") != 0 or rec.get("result_count") != 1 or not isinstance(rec.get("result"), dict):
        raise ValueError("run failed or did not emit exactly one RESULT_JSON receipt")
    if not str(rec["result"].get("art_runtime", "")).startswith("Dalvik "):
        raise ValueError("missing actual ART runtime identity in receipt")
    return rec["result"]


def _integer(value):
    return isinstance(value, int) and not isinstance(value, bool)


def validate_measurement_metrics(rec, result):
    required = (
        "uid", "perf_event_paranoid", "instructions_status", "instructions_count",
        "instructions_open_errno", "instructions_read_errno", "instructions_thread_count",
        "instructions_backend", "instructions_affinity_checks", "instructions_affinity_failures",
        "page_faults_status", "cpu_split_status", "process_user_cpu_nanos", "process_system_cpu_nanos",
        "minor_page_faults", "major_page_faults",
        "vmhwm_status", "vmhwm_kb", "vmhwm_start_kb", "vmhwm_reset",
        "java_heap_status", "java_heap_allocated_bytes", "java_gc_count", "java_heap_error",
    )
    missing = [key for key in required if key not in result]
    if missing:
        raise ValueError("missing measurement fields: " + ",".join(missing))
    if not _integer(result["uid"]) or result["uid"] < 0:
        raise ValueError("invalid per-process uid")
    paranoid = result["perf_event_paranoid"]
    if paranoid is not None and not _integer(paranoid):
        raise ValueError("invalid perf_event_paranoid")
    if "uid" not in rec or "perf_event_paranoid" not in rec:
        raise ValueError("run envelope is missing uid or perf_event_paranoid")
    if rec["uid"] != result["uid"] or rec["perf_event_paranoid"] != paranoid:
        raise ValueError("run envelope uid/perf_event_paranoid contradicts result")

    split_status = result["cpu_split_status"]
    if split_status == "unavailable":
        if result["process_user_cpu_nanos"] is not None or result["process_system_cpu_nanos"] is not None:
            raise ValueError("unavailable CPU split must be null")
        user_cpu = system_cpu = None
    elif split_status == "available":
        user_cpu = result["process_user_cpu_nanos"]
        system_cpu = result["process_system_cpu_nanos"]
        if not _integer(user_cpu) or user_cpu < 0 or not _integer(system_cpu) or system_cpu < 0:
            raise ValueError("available CPU split fields are invalid")
        total_cpu = result.get("process_cpu_nanos")
        if total_cpu is not None:
            if not _integer(total_cpu) or total_cpu <= 0:
                raise ValueError("CPU split exists without a positive process CPU total")
            split_slack = max(10_000_000, int(total_cpu * 0.02))
            if abs((user_cpu + system_cpu) - total_cpu) > split_slack:
                raise ValueError("CPU split does not add up to the process CPU clock")
    else:
        raise ValueError("unknown cpu_split_status")

    status = result["instructions_status"]
    if status == "available":
        if (not _integer(result["instructions_count"]) or result["instructions_count"] <= 0 or
                not _integer(result["instructions_thread_count"]) or result["instructions_thread_count"] <= 0 or
                result["instructions_open_errno"] != 0 or result["instructions_read_errno"] != 0):
            raise ValueError("available instruction counter has inconsistent count/error fields")
    elif status == "unavailable":
        if result["instructions_count"] is not None or not _integer(result["instructions_thread_count"]):
            raise ValueError("unavailable instruction counter must have null count and a thread count")
        if result["instructions_open_errno"] == 0 and result["instructions_read_errno"] == 0:
            raise ValueError("unavailable instruction counter lacks a named error")
    else:
        raise ValueError("unknown instructions_status")

    backend = result["instructions_backend"]
    checks = result["instructions_affinity_checks"]
    failures = result["instructions_affinity_failures"]
    if not _integer(checks) or checks < 0 or not _integer(failures) or failures < 0:
        raise ValueError("invalid instruction affinity accounting")
    if backend == "direct":
        if checks != 0 or failures != 0 or "root_supervisor" in rec:
            raise ValueError("direct instruction record has supervisor/affinity residue")
    elif backend == "root-supervisor":
        supervisor = rec.get("root_supervisor")
        if not isinstance(supervisor, dict):
            raise ValueError("root-supervisor record lacks actual launch identity")
        if (supervisor.get("child_uid") != result["uid"] or
                supervisor.get("child_gid") != result["uid"] or
                supervisor.get("no_new_privs") != 1 or supervisor.get("cap_eff") != 0 or
                not _integer(supervisor.get("cpu")) or supervisor["cpu"] < 0 or
                supervisor.get("affinity_locked") is not True):
            raise ValueError("root supervisor did not preserve the app UID/capability/CPU contract")
        if failures != 0:
            raise ValueError("instruction counters observed CPU affinity drift")
        if status == "available" and checks <= 0:
            raise ValueError("available supervised instructions lack affinity checks")
    else:
        raise ValueError("unknown instructions_backend")

    if result["page_faults_status"] == "available":
        if not all(_integer(result[k]) and result[k] >= 0 for k in ("minor_page_faults", "major_page_faults")):
            raise ValueError("available page-fault counters are invalid")
    elif result["page_faults_status"] == "unavailable":
        if result["minor_page_faults"] is not None or result["major_page_faults"] is not None:
            raise ValueError("unavailable page-fault counters must be null")
    else:
        raise ValueError("unknown page_faults_status")

    if result["vmhwm_status"] == "available":
        if (not _integer(result["vmhwm_kb"]) or result["vmhwm_kb"] <= 0 or
                not _integer(result["vmhwm_start_kb"]) or result["vmhwm_start_kb"] <= 0 or
                result["vmhwm_kb"] < result["vmhwm_start_kb"] or
                not isinstance(result["vmhwm_reset"], bool)):
            raise ValueError("available VmHWM fields are inconsistent")
    elif result["vmhwm_status"] == "unavailable":
        if result["vmhwm_kb"] is not None or not isinstance(result["vmhwm_reset"], bool):
            raise ValueError("unavailable VmHWM must be null and state reset status")
    else:
        raise ValueError("unknown vmhwm_status")

    if result["java_heap_status"] == "available":
        if (not _integer(result["java_heap_allocated_bytes"]) or result["java_heap_allocated_bytes"] < 0 or
                not _integer(result["java_gc_count"]) or result["java_gc_count"] < 0 or
                not isinstance(result["java_heap_error"], str)):
            raise ValueError("available ART heap/GC counters are invalid")
    elif result["java_heap_status"] == "unavailable":
        if (result["java_heap_allocated_bytes"] is not None or result["java_gc_count"] is not None or
                not isinstance(result["java_heap_error"], str) or not result["java_heap_error"]):
            raise ValueError("unavailable ART heap/GC counters need null values and an error")
    else:
        raise ValueError("unknown java_heap_status")


def validate_bench(rec, layer, args, expected_sha):
    r = _runtime_result(rec)
    validate_measurement_metrics(rec, r)
    if r.get("cpu_split_status") != "available":
        raise ValueError("formal bench requires a user/system CPU split")
    if r.get("layer") != layer or r.get("workload_sha256") != expected_sha or r.get("workload_bytes") != args.workload_bytes:
        raise ValueError("wrong layer or workload identity")
    for key in ("process_cpu_nanos", "wall_nanos"):
        if not isinstance(r.get(key), (int, float)) or r[key] <= 0:
            raise ValueError("missing positive " + key)
    if r.get("cpu_source") != "jni:clock_gettime(CLOCK_PROCESS_CPUTIME_ID)":
        raise ValueError("formal CPU comparison requires the checked JNI process clock")
    digest = r.get("transcript_sha256", "")
    if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
        raise ValueError("missing final transcript digest")
    if layer == "B" and (r.get("metrics_input_bytes") != args.workload_bytes or
                         r.get("published_frames", 0) <= 0 or r.get("frames_consumed", 0) <= 0):
        raise ValueError("worker did not account for all bytes and consume real frames")


def validate_cache(rec):
    r = _runtime_result(rec)
    validate_measurement_metrics(rec, r)
    rows = r.get("rows")
    if not isinstance(rows, int) or rows <= 0 or r.get("kind") != "cache_check":
        raise ValueError("wrong cache geometry or result kind")
    expected = [("baseline-full-copy", rows), ("idle-nochange", 0), ("sparse-single-row", 1),
                ("full-fill", rows), ("scroll-rotate", rows), ("viewport-pan-up", 1),
                ("viewport-pan-back", 1), ("block-copy-3-rows", 3), ("resize-full-dirty", rows)]
    scenarios = r.get("scenarios", [])
    if [s.get("name") for s in scenarios] != [name for name, _ in expected]:
        raise ValueError("cache scenario roster is missing, duplicated, unknown or reordered")
    for s, (name, new) in zip(scenarios, expected):
        if s.get("new_rows") != new or s.get("expected_new_rows") != new or s.get("reused_rows") != rows-new:
            raise ValueError("cache row identity obligation failed: " + name)
        for key in ("expect_ok", "content_matches_fresh_copy", "snapshot_stable_after_later_mutations"):
            if s.get(key) is not True:
                raise ValueError("cache contract failed: " + name + ":" + key)
    if (r.get("all_content_matches_fresh_copy") is not True or r.get("all_expectations_ok") is not True or
            r.get("immutability_mismatches") != 0 or
            r.get("total_new_rows") != sum(n for _, n in expected) or
            r.get("total_reused_rows") != sum(rows-n for _, n in expected)):
        raise ValueError("cache summary contradicts row-level obligations")


def record(path, entry):
    with open(path, "a") as f:
        f.write(json.dumps(entry, sort_keys=True) + "\n")


def print_run(tag, rec):
    r = rec.get("result")
    if not r:
        print("%s\tNO_RESULT\trc=%s\tstderr=%s" % (tag, rec["rc"], rec["stderr_tail"][:400]))
        return
    print("%s\tlayer=%s\tbytes=%d\tcpu_ms=%.1f\twall_ms=%.1f\tMBps_cpu=%.2f\tappend=%s\tpublished=%s"
          "\tsnapshot_ms=%s\tread_ms=%s\tappend_ms=%s\tsha=%s"
          % (tag, r.get("layer"), r.get("workload_bytes", 0),
             (r.get("process_cpu_nanos") or 0) / 1e6, (r.get("wall_nanos") or 0) / 1e6,
             (r.get("bytes_per_cpu_second") or 0) / 1e6, r.get("append_commands"),
             r.get("published_frames"), fmt_ns(r.get("metrics_snapshot_nanos_wall")),
             fmt_ns(r.get("metrics_read_nanos_wall")), fmt_ns(r.get("metrics_append_nanos_wall")),
             (r.get("transcript_sha256") or "")[:12]))


def fmt_ns(v):
    if v is None or v < 0:
        return "n/a"
    return "%.2f" % (v / 1e6)


def run_block(args, build_dir, jsonl, meta, sequence, workload, warmup):
    """Run one serial block; returns the list of bench results."""
    results = []
    for idx, layer in enumerate(sequence):
        run_index = len(meta["runs"])
        harness_args = ["mode=" + layer, "label=%s-%d" % (meta["tag"], run_index),
                        "workload=" + workload, "warmup=" + warmup,
                        "cpuLib=" + os.path.join(build_dir, "lib", "libartcpuclock.so"),
                        "frameBytes=" + str(args.frame_bytes),
                        "columns=" + str(args.columns), "rows=" + str(args.rows),
                        "transcriptRows=" + str(args.transcript_rows),
                        "jit=" + ("true" if args.jit else "false")]
        rec = run_art(args, build_dir, harness_args, args.timeout)
        rec.update({"run_index": run_index, "layer": layer, "started_at": time.time()})
        meta["runs"].append({"run_index": run_index, "layer": layer, "rc": rec["rc"],
                             "secs": rec["secs"], "argv": rec["argv"]})
        record(jsonl, {"kind": "bench", "meta": meta["header"], "run": rec})
        print_run("%s#%d" % (layer, run_index), rec)
        if rec["rc"] != 0 or rec["result"] is None:
            raise SystemExit("ART run failed (layer %s rc=%d): %s" % (layer, rec["rc"], rec["stderr_tail"][:800]))
        validate_bench(rec, layer, args, meta["header"]["workload_sha256"])
        results.append(rec["result"])
    return results


def run_cache(args, build_dir, jsonl, meta, label):
    rec = run_art(args, build_dir, ["mode=C", "label=" + label,
                                    "cpuLib=" + os.path.join(build_dir, "lib", "libartcpuclock.so"),
                                    "columns=" + str(args.columns), "rows=" + str(args.rows),
                                    "transcriptRows=" + str(args.transcript_rows)], args.timeout)
    record(jsonl, {"kind": "cache", "meta": meta["header"], "run": rec})
    r = rec["result"]
    if rec["rc"] != 0 or r is None:
        raise SystemExit("cache check failed rc=%d: %s" % (rec["rc"], rec["stderr_tail"][:800]))
    print("C\t%s\treused=%d\tnew=%d\tcopied_utf16=%d\tcopied_bytes=%d\tcontent_match=%s\texpect_ok=%s\timmutability_mismatches=%d"
          % (label, r["total_reused_rows"], r["total_new_rows"], r["total_copied_utf16_chars"],
             r["total_copied_bytes"], r["all_content_matches_fresh_copy"], r["all_expectations_ok"],
             r["immutability_mismatches"]))
    validate_cache(rec)
    for s in r["scenarios"]:
        print("C.scenario\t%-20s\treused=%2d\tnew=%2d\texpected_new=%2d\tutf16=%5d\tstyleB=%5d\tstartsB=%5d\t"
              "reuse_ns=%7d\tfresh_ns=%7d\tmatch=%s\tok=%s"
              % (s["name"], s["reused_rows"], s["new_rows"], s["expected_new_rows"],
                 s["copied_utf16_chars"], s["copied_style_bytes"], s["copied_column_starts_bytes"],
                 s["reuse_capture_nanos_wall"], s["fresh_copy_nanos_wall"],
                 s["content_matches_fresh_copy"], s["expect_ok"]))
    return r


def run_instruction_self_check(args, build_dir, jsonl, meta):
    samples = []
    for index in range(args.self_check_runs):
        rec = run_art(args, build_dir, ["mode=S", "label=selfcheck-%d" % index,
                                        "cpuLib=" + os.path.join(build_dir, "lib", "libartcpuclock.so"),
                                        "iterations=" + str(args.self_check_iterations)], args.timeout)
        rec.update({"run_index": index, "uid": os.getuid(), "perf_event_paranoid": rec.get("perf_event_paranoid")})
        if rec["rc"] != 0 or rec["result"] is None:
            record(jsonl, {"kind": "self_check", "meta": meta["header"], "run": rec})
            raise SystemExit("instruction self-check ART run failed: rc=%d stderr=%s" % (rec["rc"], rec["stderr_tail"][-800:]))
        result = _runtime_result(rec)
        validate_measurement_metrics(rec, result)
        if (result.get("kind") != "instruction_self_check" or
                result.get("iterations") != args.self_check_iterations or
                not _integer(result.get("checksum")) or
                not _integer(result.get("cpu_nanos")) or result["cpu_nanos"] <= 0):
            raise SystemExit("instruction self-check receipt is malformed")
        samples.append(result)
        record(jsonl, {"kind": "self_check", "meta": meta["header"], "run": rec})
        print("SELF_CHECK run=%d iterations=%d instructions=%s (%s; threads=%s) cpu_ns=%d"
              % (index, args.self_check_iterations, result.get("instructions_count"),
                 result.get("instructions_status"), result.get("instructions_thread_count"), result["cpu_nanos"]))

    if len({sample["checksum"] for sample in samples}) != 1:
        raise SystemExit("known-loop checksum varied across self-check runs")
    cpu_values = [sample["cpu_nanos"] for sample in samples]
    instruction_values = [sample["instructions_count"] for sample in samples
                          if sample["instructions_status"] == "available"]
    def dispersion(values):
        if len(values) < 2:
            return {"n": len(values), "mean": statistics.mean(values) if values else None,
                    "cv": None, "range_over_median_pct": None}
        median = statistics.median(values)
        mean = statistics.mean(values)
        return {"n": len(values), "min": min(values), "median": median, "max": max(values),
                "mean": mean, "cv": statistics.pstdev(values) / mean if mean else None,
                "range_over_median_pct": 100.0 * (max(values) - min(values)) / median if median else None}
    instruction_stats = dispersion(instruction_values)
    cpu_stats = dispersion(cpu_values)
    instruction_status = ("available" if len(instruction_values) == len(samples) else
                          ("unavailable" if not instruction_values else "partial_unavailable"))
    instruction_stable = (instruction_stats["cv"] is not None and instruction_stats["cv"] <= 0.02
                          if instruction_status == "available" else None)
    summary = {
        "iterations": args.self_check_iterations,
        "checksum": samples[0]["checksum"],
        "instruction_status": instruction_status,
        "instructions": instruction_stats,
        "process_cpu_nanos": cpu_stats,
        "instruction_stability_cv_limit": 0.02,
        "instructions_stable": instruction_stable,
        "instruction_conclusion": ("stable" if instruction_stable is True else
                                   ("unstable: CV above 2%" if instruction_stable is False else
                                    "unavailable; no instruction stability conclusion")),
        "samples": len(samples),
    }
    meta["instruction_self_check"] = summary
    record(jsonl, {"kind": "self_check_summary", "meta": meta["header"], "summary": summary})
    print("SELF_CHECK_SUMMARY instructions=%s cpu=%s instruction_status=%s instructions_stable=%s"
          % (summary["instructions"], summary["process_cpu_nanos"], summary["instruction_status"], summary["instructions_stable"]))
    return summary


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--repo", default=REPO_DEFAULT)
    ap.add_argument("--rev", default=DEFAULT_REV)
    ap.add_argument("--build-dir", default=None, help="new/empty owned output; default under TERMUX_ART_PERF_OUTPUT_DIR, TMPDIR, or $HOME/.cache/termux-harness")
    ap.add_argument("--mode", choices=["build", "calibrate", "measure"], default="calibrate")
    ap.add_argument("--workload-bytes", type=int, default=1 << 20)
    ap.add_argument("--warmup-bytes", type=int, default=64 << 10)
    ap.add_argument("--frame-bytes", type=int, default=4096)
    ap.add_argument("--columns", type=int, default=80)
    ap.add_argument("--rows", type=int, default=24)
    ap.add_argument("--transcript-rows", type=int, default=2000)
    ap.add_argument("--jit", action="store_true", help="enable JIT (default: -Xusejit:false)")
    ap.add_argument("--root-perf", action="store_true",
                    help="use a root-only counter supervisor; ART still execs as the calling app UID")
    ap.add_argument("--perf-cpu", type=int, default=None,
                    help="CPU shared by supervisor and all measured threads; required with --root-perf")
    ap.add_argument("--blocks", type=int, default=1, help="ABBA+AA blocks for --mode measure")
    ap.add_argument("--timeout", type=int, default=180, help="per-ART-process timeout seconds")
    ap.add_argument("--self-check-runs", type=int, default=7, help="independent ART invocations for the known-loop instruction calibration")
    ap.add_argument("--self-check-iterations", type=int, default=1000000, help="iterations in the known-loop calibration")
    args = ap.parse_args()

    if args.workload_bytes > (2 << 20) and args.mode != "measure":
        raise SystemExit("refusing >2 MiB in %s mode; use --mode measure for formal runs" % args.mode)

    if args.blocks < 1 or args.frame_bytes < 1 or args.workload_bytes < 1 or args.warmup_bytes < 1:
        raise SystemExit("blocks and byte lengths must be positive")
    if args.self_check_runs < 3 or args.self_check_iterations < 1:
        raise SystemExit("self-check requires at least 3 runs and positive iterations")
    if args.root_perf and args.perf_cpu is None:
        raise SystemExit("--root-perf requires an explicit --perf-cpu selected on this device")
    if not args.root_perf and args.perf_cpu is not None:
        raise SystemExit("--perf-cpu is only meaningful with --root-perf")
    if args.perf_cpu is not None and args.perf_cpu < 0:
        raise SystemExit("--perf-cpu must be nonnegative")
    args._launch_counter = 0
    rev_requested = args.rev
    rev_resolved = git(args.repo, "rev-parse", "--verify", args.rev + "^{commit}").strip()
    args.rev = rev_resolved
    if args.build_dir is None:
        output_root = (os.environ.get("TERMUX_ART_PERF_OUTPUT_DIR") or os.environ.get("TMPDIR") or
                       os.path.join(os.path.expanduser("~"), ".cache", "termux-harness"))
        output_root = os.path.abspath(os.path.expanduser(output_root))
        ensure_dir(output_root)
        args.build_dir = tempfile.mkdtemp(prefix="termux-art-perf-", dir=output_root)
    else:
        args.build_dir = os.path.abspath(os.path.expanduser(args.build_dir))
        if os.path.islink(args.build_dir) or (os.path.exists(args.build_dir) and
                (not os.path.isdir(args.build_dir) or os.listdir(args.build_dir))):
            raise SystemExit("build-dir must be new or empty; old evidence is never overwritten")
    print("OUTPUT=" + args.build_dir, flush=True)
    build_dir = build(args)
    work, work_sha = ensure_workload(build_dir, "workload.bin", args.workload_bytes, 20261031)
    warm, warm_sha = ensure_workload(build_dir, "warmup.bin", args.warmup_bytes, 20261032)

    header = {
        "formal_measurement": args.mode == "measure",
        "mode": args.mode,
        "repo": args.repo,
        "rev_requested": rev_requested,
        "rev_resolved": rev_resolved,
        "art": DALVIKVM,
        "uid": os.getuid(),
        "instruction_backend": "root-supervisor" if args.root_perf else "direct",
        "perf_cpu": args.perf_cpu,
        "perf_event_paranoid": read_perf_event_paranoid(),
        "classpath_container": "JAR ZIP containing classes.dex",
        "art_args": ("-Xusejit:false " if not args.jit else "") + "-Xnoimage-dex2oat -Xallowinmemorycompilation",
        "jit": args.jit,
        "boot_jars": BOOT_JARS,
        "workload": work,
        "workload_sha256": work_sha,
        "workload_bytes": args.workload_bytes,
        "warmup": warm,
        "warmup_sha256": warm_sha,
        "frame_bytes": args.frame_bytes,
        "worker_queue_bytes": 65536, "worker_batch_bytes": 32768, "worker_receive_bytes": 65536,
        "columns": args.columns,
        "rows": args.rows,
        "transcript_rows": args.transcript_rows,
        "dex_sha256": sha256(os.path.join(build_dir, "dex", "classes.dex")),
        "note": ("bare ART with JIT disabled and -Xnoimage-dex2oat: not an installed-app AOT/JIT "
                 "form; do not extrapolate online/device speed from these numbers"),
    }
    tag = time.strftime("%Y%m%d-%H%M%S")
    jsonl = os.path.join(build_dir, "runs-%s-%s.jsonl" % (args.mode, tag))
    meta = {"header": header, "tag": args.mode, "runs": []}

    print("META\trev=%s\tsha=%s\tbytes=%d\tframes=%d\tjit=%s"
          % (rev_resolved[:12], work_sha[:16], args.workload_bytes,
             (args.workload_bytes + args.frame_bytes - 1) // args.frame_bytes, args.jit))

    if args.mode != "build":
        canary = run_canary(args, build_dir)
        record(jsonl, {"kind": "canary", "meta": header, "run": canary})
        print("CANARY PASS uid=%d paranoid=%s receipt=%s"
              % (canary["uid"], canary["perf_event_paranoid"], canary["receipt_path"]))

    if args.mode == "build":
        print("BUILD_ONLY\trev=%s\tdex=%s" % (rev_resolved[:12], os.path.join(build_dir, "dex", "classes.dex")))
        return

    if args.mode == "calibrate":
        a = run_block(args, build_dir, jsonl, meta, ["A"], work, warm)
        b = run_block(args, build_dir, jsonl, meta, ["B"], work, warm)
        self_check = run_instruction_self_check(args, build_dir, jsonl, meta)
        cache = run_cache(args, build_dir, jsonl, meta, "calibrate-C")
        checks = {
            "transcript_A_eq_B": a[0]["transcript_sha256"] == b[0]["transcript_sha256"],
            "B_input_bytes_complete": b[0]["metrics_input_bytes"] == args.workload_bytes,
            "B_published_frames_positive": b[0]["published_frames"] > 0,
            "B_consumed_frames_positive": b[0]["frames_consumed"] > 0,
            "cpu_clock_is_jni": str(b[0]["cpu_source"]).startswith("jni:"),
            "known_loop_records_complete": self_check["samples"] == args.self_check_runs,
            "known_loop_instruction_counter_stable": (self_check["instructions_stable"]
                if self_check["instruction_status"] == "available" else None),
            "cache_content_match": cache["all_content_matches_fresh_copy"],
            "cache_expectations_ok": cache["all_expectations_ok"],
            "cache_immutability_ok": cache["immutability_mismatches"] == 0,
        }
        for k, v in checks.items():
            outcome = "UNAVAILABLE" if v is None else ("PASS" if v else "FAIL")
            print("CHECK %s %s" % (k, outcome))
        meta["checks"] = checks
        meta["calibration_label"] = "NOT a formal measurement (single bounded pass)"
        print("CALIBRATION_ONLY\tform this run is functional calibration, not formal throughput measurement")
        print("JSONL\t" + jsonl)
        if any(v is False for v in checks.values()):
            raise SystemExit("calibration checks failed")
        return

    # measure: ABBA + AA placebo, strictly serial, several blocks.
    blocks = []
    for block in range(args.blocks):
        seq = ["A", "B", "B", "A", "A", "A"]
        res = run_block(args, build_dir, jsonl, meta, seq, work, warm)
        block_rec = {"block": block, "sequence": seq,
                     "cpu_nanos": [r["process_cpu_nanos"] for r in res],
                     "aa_drift_cpu_ratio": res[5]["process_cpu_nanos"] / res[0]["process_cpu_nanos"],
                     "aa_adjacent_cpu_ratio": res[5]["process_cpu_nanos"] / res[4]["process_cpu_nanos"],
                     "instructions_count": [r["instructions_count"] for r in res],
                     "instructions_status": [r["instructions_status"] for r in res],
                     "wall_nanos": [r["wall_nanos"] for r in res],
                     "transcript_sha_equal": len({r["transcript_sha256"] for r in res}) == 1}
        if not block_rec["transcript_sha_equal"]:
            raise SystemExit("ABBA/AA block produced different final transcripts")
        blocks.append(block_rec)
        print("BLOCK\t%d\t%s\tsha_equal=%s" % (block, seq, block_rec["transcript_sha_equal"]))
    run_cache(args, build_dir, jsonl, meta, "measure-C")
    meta["blocks"] = blocks
    record(jsonl, {"kind": "meta", "meta": header, "blocks": blocks})
    print("JSONL\t" + jsonl)


if __name__ == "__main__":
    main()
