#!/usr/bin/env python3
"""Headless Canvas/Bitmap differential lab for the real Termux TerminalRenderer.

What this builds
----------------
* Freezes the real terminal-emulator sources and the rendering subset of
  terminal-view (TerminalRenderer, TerminalRenderFrame, TerminalRowSkipPolicy,
  TerminalRenderStepMetrics) from a pinned git commit with ``git show`` — the
  hot worktree is never read as source.
* Compiles them with javac --release 8 and dexes with D8 (min-api 26).
* Builds a JNI clock_gettime(CLOCK_PROCESS_CPUTIME_ID) helper.
* Runs the harness on the real ART/framework runtime via
  ``/system/bin/app_process64`` with ambient environment minus LD_PRELOAD and
  LD_LIBRARY_PATH, and CLASSPATH pointing at the lab DEX.

Two workloads, two render legs
------------------------------
* full:  every frame rewrites all 80x24 cells with per-cell truecolor SGR.
* mixed: frame 0 fills the screen, later frames rewrite only rows [4,20).
Leg A = render(frame, canvas) full redraw.
Leg B = render(frame, canvas, true, previousFrame) clean-row skip.

Gates
-----
* equivalence: A and B render every frame into two retained same-size bitmaps;
  ``getPixels`` arrays are compared with exact ``Arrays.equals``. Any differing
  pixel fails the run (rc=3).
* negative control: an isolated copy of TerminalRowSkipPolicy (never the
  worktree) unconditionally skips the middle row; the same gate must report a
  mismatch. The run fails if the mutation is not detected.
* measurement: ABBA blocks, >=2 rounds, process CPU + wall + render-step
  counters per block. All blocks must end with the same 128-bit pixel
  fingerprint, and every command's rc/stdout/stderr is preserved.
* paired cross-check (``--mode paired``): both legs render each frame
  back-to-back into their own retained bitmaps (alternating which goes first)
  and are timed individually, so they share the same thermal/frequency state.

Boundary: CPU rasterization on a software Bitmap. Not GPU, RenderThread, real
view frame pacing, or input-to-present latency. No root, no APK install, no
device/app state changes.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

import candidate
import candidate_atlas
import instrument

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
DEFAULT_REV = "0b5e92864888b5c960b013d6a72bf48b7353d157"
EMU_DIR = "terminal-emulator/src/main/java/com/termux/terminal"
VIEW_FILES = [
    "terminal-view/src/main/java/com/termux/view/TerminalRenderer.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRenderFrame.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRowSkipPolicy.java",
    "terminal-view/src/main/java/com/termux/view/TerminalRenderStepMetrics.java",
]
RENDERER_REL = "terminal-view/src/main/java/com/termux/view/TerminalRenderer.java"
MAIN_CLASS = "com.termux.terminal.LocalArtRender"
# Leg C (candidate) lives in the same dex as the baseline renderer but in a
# distinct class, so the paint gate compares two different implementations.
PAINT_MAIN = "com.termux.terminal.PaintLegs"
PAINT_HARNESS_NAME = "PaintLegs.java"
WORKLOADS = ("full", "mixed")
# full-attrs = the same 1,920 per-cell truecolor runs as full, plus a
# deterministic SGR attribute mix (bold/dim/italic/underline/inverse/strike and
# a rare INVISIBLE cell) so the candidate's boolean guards actually toggle.
PAINT_WORKLOADS = ("full", "mixed", "full-attrs")
FONT_ROBOTO = "/system/fonts/Roboto-Regular.ttf"
FONT_MONO = "/system/fonts/DroidSansMono.ttf"
# Phase-decomposition runs. The same frame bytes, three renderer situations:
#   full@roboto       - the lab's pinned baseline font (proportional: the
#                       renderer rescales ~every cell through fontWidthMismatch)
#   full@mono         - a true monospace terminal font: same cells, same style
#                       churn, but no per-cell rescale
#   full-rowstyle@mono- identical frame bytes and glyph mix, but one style per
#                       row, so the renderer emits ~24 runs of 80 glyphs instead
#                       of 1920 runs of 1 glyph (per-call vs per-glyph control)
STAGE_RUNS = (
    ("full@roboto", "full", FONT_ROBOTO),
    ("full@mono", "full", FONT_MONO),
    ("full-rowstyle@mono", "full-rowstyle", FONT_MONO),
)
APP_PROCESS = "/system/bin/app_process64"
SCRATCH_BASE = Path.home() / ".hermes" / "cache" / "scratch" / "termux-art-render"
D8 = Path.home() / "android-sdk" / "build-tools" / "35.0.0" / "lib" / "d8.jar"
ANDROID_JAR = Path.home() / "android-sdk" / "platforms" / "android-36" / "android.jar"
ANNOTATION_JAR = (Path.home() / ".gradle" / "caches" / "modules-2" / "files-2.1"
                  / "androidx.annotation" / "annotation" / "1.3.0")


class UsageError(Exception):
    pass


class StageError(Exception):
    pass


def utc_stamp():
    return datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ")


def sha_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def run(argv, cwd=None, timeout=900):
    started = time.time()
    proc = subprocess.run([str(a) for a in argv], cwd=str(cwd) if cwd else None,
                          stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                          stderr=subprocess.PIPE, timeout=timeout, check=False)
    return proc.returncode, proc.stdout.decode("utf-8", "replace"), \
        proc.stderr.decode("utf-8", "replace"), time.time() - started


def git(*args):
    rc, out, err, _ = run(["git", "-C", str(REPO)] + list(args), timeout=120)
    if rc != 0:
        raise StageError("git %s rc=%d: %s" % (" ".join(args), rc, err.strip()[:500]))
    return out


def prepare_dir(path, label):
    """Return a fresh directory; refuse to reuse or overwrite anything."""
    path = Path(path).expanduser()
    if path.exists():
        if not path.is_dir():
            raise UsageError("%s exists and is not a directory: %s" % (label, path))
        if any(path.iterdir()):
            raise UsageError("%s must be new or empty; refusing to overwrite %s" % (label, path))
    else:
        path.mkdir(parents=True)
    if not os.access(path, os.W_OK | os.X_OK):
        raise UsageError("%s is not writable: %s" % (label, path))
    return path.resolve()


def find_annotation_jar():
    if ANNOTATION_JAR.is_dir():
        for p in ANNOTATION_JAR.rglob("*.jar"):
            return p
    return None


def find_java_home():
    javac = shutil.which("javac")
    if not javac:
        raise StageError("javac not found")
    home = Path(os.path.realpath(javac)).parents[1]
    if not (home / "include" / "jni.h").exists():
        raise StageError("JAVA_HOME with include/jni.h not found at %s" % home)
    return home


# --------------------------------------------------------------------- freeze

def freeze_sources(rev, frozen_root):
    paths = [p for p in git("ls-tree", "-r", "--name-only", rev, EMU_DIR).splitlines()
             if p.endswith(".java")]
    paths.extend(VIEW_FILES)
    manifest = []
    for rel in paths:
        rc, out, err, _ = run(["git", "-C", str(REPO), "show", "%s:%s" % (rev, rel)])
        if rc != 0 or not out:
            raise StageError("git show %s:%s failed rc=%d: %s" % (rev, rel, rc, err.strip()[:300]))
        dest = frozen_root / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_bytes(out.encode("utf-8"))
        os.chmod(dest, 0o444)
        manifest.append({"path": rel, "bytes": len(out.encode("utf-8")),
                         "sha256": hashlib.sha256(out.encode("utf-8")).hexdigest()})
    return manifest


def build_compile(src_root, classes_dir, extra_sources, log_path):
    sources = sorted(str(p) for p in src_root.rglob("*.java"))
    sources += [str(p) for p in extra_sources]
    annotation = find_annotation_jar()
    cp = str(ANDROID_JAR) + ((os.pathsep + str(annotation)) if annotation else "")
    classes_dir.mkdir(parents=True, exist_ok=True)
    cmd = ["javac", "--release", "8", "-nowarn", "-encoding", "UTF-8",
           "-cp", cp, "-d", str(classes_dir)] + sources
    rc, out, err, secs = run(cmd, cwd=REPO)
    log_path.write_text("$ %s\nrc=%d\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                        % (" ".join(cmd), rc, out, err))
    if rc != 0:
        raise StageError("javac failed rc=%d (see %s): %s" % (rc, log_path, err[-1500:]))
    return {"rc": rc, "sources": len(sources), "seconds": secs,
            "annotation_jar": str(annotation) if annotation else None}


def build_dex(classes_dir, dex_dir, log_path):
    dex_dir.mkdir(parents=True, exist_ok=True)
    classes = sorted(str(p) for p in classes_dir.rglob("*.class"))
    cmd = ["java", "-cp", str(D8), "com.android.tools.r8.D8", "--min-api", "26",
           "--lib", str(ANDROID_JAR), "--output", str(dex_dir)] + classes
    rc, out, err, secs = run(cmd, cwd=REPO)
    log_path.write_text("$ %s\nrc=%d\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                        % (" ".join(cmd), rc, out, err))
    if rc != 0:
        raise StageError("D8 failed rc=%d (see %s): %s" % (rc, log_path, err[-1500:]))
    dex = dex_dir / "classes.dex"
    if not dex.exists():
        raise StageError("D8 produced no classes.dex in %s" % dex_dir)
    os.chmod(dex, 0o444)
    return {"rc": rc, "classes": len(classes), "seconds": secs,
            "dex": str(dex), "sha256": sha_file(dex), "bytes": dex.stat().st_size}


def build_jni(build_dir, log_path):
    java_home = find_java_home()
    build_dir.mkdir(parents=True, exist_ok=True)
    lib = build_dir / "libartcpuclock.so"
    cmd = ["clang", "-shared", "-fPIC", "-O2",
           "-I", str(java_home / "include"), "-I", str(java_home / "include" / "linux"),
           str(HERE / "jni" / "art_cpu_clock.c"), "-o", str(lib)]
    rc, out, err, secs = run(cmd, cwd=REPO)
    log_path.write_text("$ %s\nrc=%d\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                        % (" ".join(cmd), rc, out, err))
    if rc != 0 or not lib.exists():
        raise StageError("clang failed rc=%d (see %s): %s" % (rc, log_path, err[-1500:]))
    return {"rc": rc, "seconds": secs, "path": str(lib), "sha256": sha_file(lib)}


def build_instrumented(frozen, build, harness_sources, out):
    """Compile an isolated copy of the frozen tree with phase timers injected.

    The copy lives under the build dir; the frozen tree, the worktree and the
    production source are never modified. The exact instrumented source is
    written into the evidence dir for audit.
    """
    inst_root = build / "inst-frozen"
    shutil.copytree(frozen, inst_root)
    dest = inst_root / RENDERER_REL
    os.chmod(dest, 0o644)
    patched, applied = instrument.patch_renderer(dest.read_text())
    dest.write_text(patched)
    os.chmod(dest, 0o444)
    (out / "logs" / "instr_TerminalRenderer.java").write_text(patched)
    classes = build / "inst-classes"
    info = build_compile(inst_root, classes, harness_sources, out / "logs" / "javac_instr.log")
    dex = build_dex(classes, build / "inst-dex", out / "logs" / "d8_instr.log")
    return info, dex, applied



def build_paint_candidate(frozen, build, harness_sources, out):
    """One dex holding the baseline renderer plus two isolated copies of it.

    * ``TerminalRendererCand``       - the candidate change (paint state differential).
    * ``TerminalRendererCandBroken`` - the same code with the bold guard sabotaged
      (the candidate-specific negative control).

    The copies are renamed *inside* package ``com.termux.view`` so they keep the
    same package-private access and can live in the same dex as the baseline
    class. One process therefore compares two genuinely different
    implementations per frame; the worktree, the frozen tree and the production
    source file are never touched.
    """
    root = build / "paint-frozen"
    shutil.copytree(frozen, root)
    base = root / RENDERER_REL
    source = base.read_text()

    cand_src, cand_steps = candidate.apply_paint_state(source, candidate.CAND_CLASS)
    broken_src, _ = candidate.apply_paint_state(source, candidate.BROKEN_CLASS)
    broken_src, broken_steps = candidate.break_bold_guard(broken_src)

    classes = []
    for name, body in ((candidate.CAND_CLASS, cand_src), (candidate.BROKEN_CLASS, broken_src)):
        dest = base.parent / (name + ".java")
        dest.write_text(body)
        os.chmod(dest, 0o444)
        copy = out / "logs" / (name + ".java")
        copy.write_text(body)
        classes.append({"class": "com.termux.view." + name, "path": str(dest),
                        "evidence_copy": str(copy),
                        "sha256": hashlib.sha256(body.encode("utf-8")).hexdigest()})
    info = build_compile(root, build / "paint-classes", harness_sources,
                         out / "logs" / "javac_paint.log")
    dex = build_dex(build / "paint-classes", build / "paint-dex", out / "logs" / "d8_paint.log")
    return {"dex": dex, "javac": info, "classes": classes,
            "steps": {"candidate": cand_steps, "broken": broken_steps}}


def build_atlas_candidate(frozen, build, harness_sources, out):
    """Same dual-class trick as build_paint_candidate, but the candidate change
    is the glyph atlas (candidate_atlas.py) and the negative control disables
    anti-alias inside tiles."""
    root = build / "atlas-frozen"
    shutil.copytree(frozen, root)
    base = root / RENDERER_REL
    source = base.read_text()
    cand_src, cand_steps = candidate_atlas.apply_atlas(source, candidate.CAND_CLASS)
    broken_src, _ = candidate_atlas.apply_atlas(source, candidate.BROKEN_CLASS)
    broken_src, broken_steps = candidate_atlas.break_antialias(broken_src)
    classes = []
    for name, body in ((candidate.CAND_CLASS, cand_src), (candidate.BROKEN_CLASS, broken_src)):
        dest = base.parent / (name + ".java")
        dest.write_text(body)
        os.chmod(dest, 0o444)
        copy = out / "logs" / ("atlas_" + name + ".java")
        copy.write_text(body)
        classes.append({"class": "com.termux.view." + name, "path": str(dest),
                        "evidence_copy": str(copy),
                        "sha256": hashlib.sha256(body.encode("utf-8")).hexdigest()})
    info = build_compile(root, build / "atlas-classes", harness_sources,
                         out / "logs" / "javac_atlas.log")
    dex = build_dex(build / "atlas-classes", build / "atlas-dex", out / "logs" / "d8_atlas.log")
    return {"dex": dex, "javac": info, "classes": classes,
            "steps": {"candidate": cand_steps, "broken": broken_steps}}


# ------------------------------------------------------------------ mutation

def write_mutated_policy(frozen_policy, dest):
    text = frozen_policy.read_text()
    needle = "        if (current == null) return false;"
    if text.count(needle) != 1:
        raise StageError("mutation anchor not unique in %s" % frozen_policy)
    injected = needle + "\n" + (
        "        // NEGATIVE CONTROL (isolated lab copy, never the worktree):\n"
        "        // unconditionally skip the middle row even when it changed.\n"
        "        if (retainedCanvas && previous != null\n"
        "                && row == current.topRow + (current.endRow - current.topRow) / 2) return true;")
    dest.write_text(text.replace(needle, injected))
    os.chmod(dest, 0o444)
    return injected


# ---------------------------------------------------------------------- runs

def run_harness(label, dex, cpu_lib, args, out_dir, seq, main_class=MAIN_CLASS):
    log = out_dir / "logs" / ("%02d_%s.log" % (seq, label))
    argv = ["env", "-u", "LD_PRELOAD", "-u", "LD_LIBRARY_PATH",
            "CLASSPATH=" + str(dex), APP_PROCESS, "/system/bin", main_class] + args
    rc, stdout, stderr, secs = run(argv, cwd=REPO)
    log.write_text("$ %s\nrc=%d\nseconds=%.3f\n--- stdout ---\n%s\n--- stderr ---\n%s\n"
                   % (" ".join(argv), rc, secs, stdout, stderr))
    return {"label": label, "argv": argv, "rc": rc, "seconds": secs,
            "stdout": stdout, "stderr": stderr, "log": str(log)}


def parse_records(text):
    records = []
    for line in text.splitlines():
        parts = line.split("\t")
        if not parts:
            continue
        row = {"_tag": parts[0]}
        for token in parts[1:]:
            if "=" in token:
                k, v = token.split("=", 1)
                row[k] = v
        records.append(row)
    return records


def find_record(run_result, tag, **match):
    for rec in parse_records(run_result["stdout"]):
        if rec["_tag"] != tag:
            continue
        if all(rec.get(k) == v for k, v in match.items()):
            return rec
    return None


# -------------------------------------------------------------------- summary

def to_int(rec, key):
    return int(rec[key])


def summarise_measure(blocks):
    by_workload = {}
    for b in blocks:
        by_workload.setdefault(b["workload"], []).append(b)
    result = {}
    for workload, rows in by_workload.items():
        rounds = {}
        for b in rows:
            rounds.setdefault(int(b["round"]), {"A": [], "B": []})[b["leg"]].append(b)
        per_round = []
        for rnd in sorted(rounds):
            a = rounds[rnd]["A"]
            bb = rounds[rnd]["B"]
            a_cpu = sum(int(x["render_cpu_nanos"]) for x in a) / len(a)
            b_cpu = sum(int(x["render_cpu_nanos"]) for x in bb) / len(bb)
            a_blk = sum(int(x["block_cpu_nanos"]) for x in a) / len(a)
            b_blk = sum(int(x["block_cpu_nanos"]) for x in bb) / len(bb)
            per_round.append({
                "round": rnd,
                "a_blocks": len(a), "b_blocks": len(bb),
                "a_render_cpu_nanos_mean": a_cpu,
                "b_render_cpu_nanos_mean": b_cpu,
                "render_cpu_ratio_b_over_a": b_cpu / a_cpu if a_cpu else None,
                "a_block_cpu_nanos_mean": a_blk,
                "b_block_cpu_nanos_mean": b_blk,
                "block_cpu_ratio_b_over_a": b_blk / a_blk if a_blk else None,
                "a_frames": int(a[0]["frames"]),
                "b_skipped_rows": int(bb[0]["skipped_rows"]),
                "a_final_hash": a[0]["final_pixel_hash"],
                "b_final_hash": bb[0]["final_pixel_hash"],
            })
        result[workload] = {"blocks": rows, "per_round": per_round}
    return result



PAINT_SETTERS = ("bold", "underline", "skew", "strike", "color")


def summarise_paint_abba(blocks):
    """Per-round A/C means from PAINT_BLOCK records (A,C,C,A order)."""
    rounds = {}
    for b in blocks:
        rounds.setdefault(int(b["round"]), {"A": [], "C": []})[b["leg"]].append(b)
    per_round = []
    for rnd in sorted(rounds):
        a = rounds[rnd]["A"]
        c = rounds[rnd]["C"]
        a_cpu = sum(int(x["render_cpu_nanos"]) for x in a) / len(a)
        c_cpu = sum(int(x["render_cpu_nanos"]) for x in c) / len(c)
        a_blk = sum(int(x["block_cpu_nanos"]) for x in a) / len(a)
        c_blk = sum(int(x["block_cpu_nanos"]) for x in c) / len(c)
        per_round.append({
            "round": rnd,
            "a_blocks": len(a), "c_blocks": len(c),
            "a_render_cpu_nanos_mean": a_cpu,
            "c_render_cpu_nanos_mean": c_cpu,
            "render_cpu_ratio_c_over_a": (c_cpu / a_cpu) if a_cpu else None,
            "a_block_cpu_nanos_mean": a_blk,
            "c_block_cpu_nanos_mean": c_blk,
            "block_cpu_ratio_c_over_a": (c_blk / a_blk) if a_blk else None,
            "a_final_hash": a[0]["final_pixel_hash"],
            "c_final_hash": c[0]["final_pixel_hash"],
        })
    return per_round


def summarise_paint_setters(counter_rec, frames):
    """Per-frame Paint setter accounting.

    ``attempts`` counts the calls the *baseline* would have made (the candidate
    helper sits on every path), ``issued`` counts the calls that reached the
    Paint. The difference is what the differential guard removed, not a save
    the baseline ever had.
    """
    per_frame = {}
    for name in PAINT_SETTERS:
        attempts = int(counter_rec.get(name + "_attempts", 0)) / float(frames)
        issued = int(counter_rec.get(name + "_issued", 0)) / float(frames)
        per_frame[name] = {
            "attempts_per_frame": attempts,
            "issued_per_frame": issued,
            "saved_per_frame": attempts - issued,
            "hit_ratio": ((attempts - issued) / attempts) if attempts else None,
        }
    bool_saved = sum(per_frame[n]["saved_per_frame"]
                     for n in ("bold", "underline", "skew", "strike"))
    return {
        "per_setter": per_frame,
        "bool_attempts_per_frame": sum(per_frame[n]["attempts_per_frame"]
                                       for n in ("bold", "underline", "skew", "strike")),
        "bool_saved_per_frame": bool_saved,
        "color_saved_per_frame": per_frame["color"]["saved_per_frame"],
        "total_saved_per_frame": bool_saved + per_frame["color"]["saved_per_frame"],
    }


STAGE_TOP = ("policy_nanos", "row_setup_nanos", "row_body_nanos")
STAGE_SUB = ("draw_call_nanos", "paint_nanos", "paint_flags_nanos", "rect_bg_nanos",
             "rect_cursor_nanos", "glyph_nanos", "measure_nanos", "projection_nanos")


def summarise_stages(frames):
    """Per-pass phase sums, plus the median pass.

    Phase times are System.nanoTime() deltas, so a descheduled process gets the
    whole preemption interval charged to whichever phase was running. On a
    shared phone one pass can therefore be inflated badly. The median pass (by
    process CPU of that pass) is the number to quote; per-phase min/median/max
    shares across passes show how stable it is.
    """
    passes = {}
    for r in frames:
        passes.setdefault(int(r["pass"]), []).append(r)
    out = []
    for p, rows in sorted(passes.items()):
        sums = {"pass": p, "frames": len(rows)}
        for key in ("cpu_ref_nanos", "cpu_inst_nanos") + STAGE_TOP + STAGE_SUB:
            sums[key] = sum(int(r.get(key, 0)) for r in rows)
        base = sums["cpu_inst_nanos"]
        draw = sums["draw_call_nanos"]
        sub = (sums["paint_nanos"] + sums["paint_flags_nanos"] + sums["rect_bg_nanos"]
               + sums["rect_cursor_nanos"] + sums["glyph_nanos"])
        shares = {
            "policy": sums["policy_nanos"],
            "row_setup": sums["row_setup_nanos"],
            "scan_runs": sums["row_body_nanos"] - draw,
            "draw_call": draw,
            "draw_paint_setup": sums["paint_nanos"],
            "draw_paint_flags": sums["paint_flags_nanos"],
            "draw_rect_bg": sums["rect_bg_nanos"],
            "draw_rect_cursor": sums["rect_cursor_nanos"],
            "draw_glyph": sums["glyph_nanos"],
            "draw_other": draw - sub,
            "projection_runs": sums["projection_nanos"],
        }
        sums["phase_nanos"] = shares
        sums["shares"] = {k: (v / base if base else None) for k, v in shares.items()}
        sums["coverage"] = ((sums["policy_nanos"] + sums["row_setup_nanos"]
                             + sums["row_body_nanos"]) / base) if base else None
        out.append(sums)
    return out


def pick_median_pass(per_pass):
    if not per_pass:
        return None
    return sorted(per_pass, key=lambda p: p["cpu_inst_nanos"])[len(per_pass) // 2]


def stage_share_range(per_pass, name):
    values = [p["shares"][name] for p in per_pass
              if p["shares"].get(name) is not None]
    if not values:
        return None
    values.sort()
    return {"min": values[0], "median": values[len(values) // 2], "max": values[-1]}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", default="all",
                    choices=["all", "build", "equiv", "measure", "paired", "stages",
                             "paint", "paintcpu", "paintall",
                             "atlas", "atlascpu", "atlasall"])
    ap.add_argument("--out", default=None)
    ap.add_argument("--build-dir", default=None)
    ap.add_argument("--rev", default=DEFAULT_REV)
    ap.add_argument("--frames", type=int, default=48)
    ap.add_argument("--rounds", type=int, default=4)
    ap.add_argument("--passes", type=int, default=3)
    args = ap.parse_args()

    stamp = utc_stamp()
    out = Path(args.out).expanduser() if args.out else HERE / "evidence" / ("run-" + stamp)
    build = Path(args.build_dir).expanduser() if args.build_dir else SCRATCH_BASE / ("build-" + stamp)
    out = prepare_dir(out, "--out")
    build = prepare_dir(build, "--build-dir")
    (out / "logs").mkdir()

    commands = []
    record = {"utc": stamp, "out": str(out), "build_dir": str(build),
              "rev_requested": args.rev, "frames": args.frames, "rounds": args.rounds,
              "commands": commands}

    try:
        rev = git("rev-parse", "--verify", args.rev + "^{commit}").strip()
        record["rev"] = rev
        frozen = build / "frozen"
        manifest = freeze_sources(rev, frozen)
        record["sources"] = manifest

        harness_sources = sorted((HERE / "java").rglob("*.java"))
        # PaintLegs references the candidate classes and therefore only compiles
        # into the paint dex; every other dex keeps the pristine baseline tree.
        base_harness = [p for p in harness_sources if p.name != PAINT_HARNESS_NAME]
        paint_harness = [p for p in harness_sources if p.name == PAINT_HARNESS_NAME]

        # Build only what this mode runs: the A/B lab, the phase instrumentation
        # and the candidate copies are independent artifacts.
        # ``build`` keeps its original meaning: build every artifact, run nothing.
        need_lab = args.mode in ("all", "build", "equiv", "measure", "paired", "stages")
        need_stages = args.mode in ("all", "build", "stages")
        need_paint = args.mode in ("paint", "paintcpu", "paintall", "build")
        need_atlas = args.mode in ("atlas", "atlascpu", "atlasall", "build")
        need_policy_mutant = args.mode in ("all", "build", "equiv", "paint", "paintall")

        jni = build_jni(build / "lib", out / "logs" / "clang_jni.log")
        record["build"] = {"jni": jni, "java_home": str(find_java_home())}

        dex = None
        if need_lab:
            classes = build / "classes"
            main_build = build_compile(frozen, classes, base_harness,
                                       out / "logs" / "javac_main.log")
            dex = build_dex(classes, build / "dex", out / "logs" / "d8_main.log")
            record["build"]["javac"] = main_build
            record["build"]["dex"] = dex

        mutant_dex = None
        if need_policy_mutant:
            # Isolated negative-control build: same frozen tree, policy mutated.
            mutant_root = build / "mutant-frozen"
            shutil.copytree(frozen, mutant_root)
            policy_rel = "terminal-view/src/main/java/com/termux/view/TerminalRowSkipPolicy.java"
            mutated = mutant_root / policy_rel
            os.chmod(mutated, 0o644)
            injected = write_mutated_policy(mutated, mutated)
            record["mutation"] = {"file": policy_rel, "injected": injected}
            mutant_classes = build / "mutant-classes"
            mutant_build = build_compile(mutant_root, mutant_classes, base_harness,
                                         out / "logs" / "javac_mutant.log")
            mutant_dex = build_dex(mutant_classes, build / "mutant-dex",
                                   out / "logs" / "d8_mutant.log")
            record["build"]["mutant_javac"] = mutant_build
            record["build"]["mutant_dex"] = mutant_dex

        inst_dex = None
        if need_stages:
            # Isolated phase-instrumented build (same frozen tree, timers injected).
            inst_javac, inst_dex, inst_steps = build_instrumented(frozen, build, base_harness, out)
            record["build"]["instr_javac"] = inst_javac
            record["build"]["instr_dex"] = inst_dex
            record["instrumentation"] = {"file": RENDERER_REL, "steps": inst_steps,
                                         "source_copy": str(out / "logs" / "instr_TerminalRenderer.java")}

        paint = None
        if need_paint:
            paint = build_paint_candidate(frozen, build, base_harness + paint_harness, out)
            record["build"]["paint_javac"] = paint["javac"]
            record["build"]["paint_dex"] = paint["dex"]
            record["paint_candidate"] = {"classes": paint["classes"], "steps": paint["steps"]}

        seq = 0
        if dex is not None and args.mode in ("all", "equiv"):
            for workload in WORKLOADS:
                seq += 1
                r = run_harness("equiv_" + workload, dex["dex"], jni["path"],
                                ["--mode", "equiv", "--workload", workload,
                                 "--frames", str(args.frames), "--cpu-lib", jni["path"]],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                r["record"] = find_record(r, "EQUIV")
                r["runtime"] = find_record(r, "RUNTIME")
                r["workload_rec"] = find_record(r, "WORKLOAD")
                record.setdefault("equiv", {})[workload] = {
                    "rc": r["rc"], "record": r["record"], "runtime": r["runtime"],
                    "workload_record": r["workload_rec"], "log": r["log"]}
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("negctl_" + workload, mutant_dex["dex"], jni["path"],
                                ["--mode", "equiv", "--workload", workload,
                                 "--frames", str(args.frames), "--cpu-lib", jni["path"],
                                 "--mutation", "always-skip-middle"],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                r["record"] = find_record(r, "EQUIV")
                record.setdefault("negctl", {})[workload] = {
                    "rc": r["rc"], "record": r["record"], "log": r["log"]}

        if dex is not None and args.mode in ("all", "measure"):
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("measure_" + workload, dex["dex"], jni["path"],
                                ["--mode", "measure", "--workload", workload,
                                 "--frames", str(args.frames), "--rounds", str(args.rounds),
                                 "--cpu-lib", jni["path"]],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                blocks = [x for x in parse_records(r["stdout"]) if x["_tag"] == "BLOCK"]
                record.setdefault("measure", {})[workload] = {
                    "rc": r["rc"], "blocks": blocks, "log": r["log"],
                    "runtime": find_record(r, "RUNTIME"),
                    "workload_record": find_record(r, "WORKLOAD")}

        if dex is not None and args.mode in ("all", "paired"):
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("paired_" + workload, dex["dex"], jni["path"],
                                ["--mode", "paired", "--workload", workload,
                                 "--frames", str(args.frames), "--passes", str(args.passes),
                                 "--cpu-lib", jni["path"]],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("paired", {})[workload] = {
                    "rc": r["rc"], "record": find_record(r, "PAIRED"),
                    "passes": [x for x in parse_records(r["stdout"]) if x["_tag"] == "PAIRED_PASS"],
                    "log": r["log"], "runtime": find_record(r, "RUNTIME")}

        if inst_dex is not None and args.mode in ("all", "stages"):
            for label, workload, font in STAGE_RUNS:
                seq += 1
                r = run_harness("stages_" + label.replace("@", "_"), inst_dex["dex"], jni["path"],
                                ["--mode", "stages", "--workload", workload, "--font", font,
                                 "--frames", str(args.frames), "--passes", str(args.passes),
                                 "--cpu-lib", jni["path"]],
                                out, seq)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                frames = [x for x in parse_records(r["stdout"]) if x["_tag"] == "STAGE_FRAME"]
                phases = [x for x in parse_records(r["stdout"]) if x["_tag"] == "STAGES_PHASE"]
                per_pass = summarise_stages(frames)
                record.setdefault("stages", {})[label] = {
                    "rc": r["rc"], "workload": workload, "font": font,
                    "record": find_record(r, "STAGES"),
                    "counts": find_record(r, "STAGES_COUNTS"),
                    "phases": {p["name"]: p for p in phases},
                    "per_pass": per_pass,
                    "median_pass": pick_median_pass(per_pass),
                    "share_ranges": {p["name"]: stage_share_range(per_pass, p["name"])
                                     for p in phases},
                    "frame_records": frames,
                    "log": r["log"], "runtime": find_record(r, "RUNTIME"),
                    "geometry": find_record(r, "GEOMETRY"),
                    "font_advances": find_record(r, "FONT_ADVANCES"),
                    "workload_record": find_record(r, "WORKLOAD")}

        # ------------------------------------------------ leg C: paint state diff
        if paint is not None and args.mode in ("paint", "paintall"):
            paint_dex = paint["dex"]["dex"]
            for workload in PAINT_WORKLOADS:
                seq += 1
                r = run_harness("paint_equiv_" + workload, paint_dex, jni["path"],
                                ["--mode", "equiv", "--workload", workload,
                                 "--frames", str(args.frames), "--cpu-lib", jni["path"]],
                                out, seq, main_class=PAINT_MAIN)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("paint_equiv", {})[workload] = {
                    "rc": r["rc"], "record": find_record(r, "PAINT_EQUIV"),
                    "classes": find_record(r, "PAINT_CLASSES"),
                    "counters": find_record(r, "PAINT_COUNTS"),
                    "geometry": find_record(r, "PAINT_GEOMETRY"),
                    "workload_record": find_record(r, "WORKLOAD"),
                    "runtime": find_record(r, "RUNTIME"), "log": r["log"]}

            # Candidate-specific negative control: the bold guard is intact but
            # the setter call is dropped whenever bold actually changes.
            # full-attrs must be caught; full cannot see it (bold never toggles
            # there), which is exactly why the attrs workload exists.
            for workload in ("full-attrs", "full"):
                seq += 1
                r = run_harness("paint_negctl_guard_" + workload, paint_dex, jni["path"],
                                ["--mode", "equiv", "--workload", workload,
                                 "--frames", str(args.frames), "--cpu-lib", jni["path"],
                                 "--mutation", "broken-bold-guard"],
                                out, seq, main_class=PAINT_MAIN)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("paint_negctl_guard", {})[workload] = {
                    "rc": r["rc"], "record": find_record(r, "PAINT_EQUIV"),
                    "counters": find_record(r, "PAINT_COUNTS"), "log": r["log"]}

            # The pre-existing control (unconditional middle-row skip) must still
            # be caught in this batch, on the pristine A/B harness.
            if mutant_dex is not None:
                for workload in WORKLOADS:
                    seq += 1
                    r = run_harness("paint_negctl_policy_" + workload, mutant_dex["dex"],
                                    jni["path"],
                                    ["--mode", "equiv", "--workload", workload,
                                     "--frames", str(args.frames), "--cpu-lib", jni["path"],
                                     "--mutation", "always-skip-middle"],
                                    out, seq)
                    commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                    record.setdefault("paint_negctl_policy", {})[workload] = {
                        "rc": r["rc"], "record": find_record(r, "EQUIV"), "log": r["log"]}

        if paint is not None and args.mode in ("paintcpu", "paintall"):
            paint_dex = paint["dex"]["dex"]
            for workload in PAINT_WORKLOADS:
                seq += 1
                r = run_harness("paint_abba_" + workload, paint_dex, jni["path"],
                                ["--mode", "abba", "--workload", workload,
                                 "--frames", str(args.frames), "--rounds", str(args.rounds),
                                 "--cpu-lib", jni["path"]],
                                out, seq, main_class=PAINT_MAIN)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("paint_abba", {})[workload] = {
                    "rc": r["rc"],
                    "blocks": [x for x in parse_records(r["stdout"]) if x["_tag"] == "PAINT_BLOCK"],
                    "record": find_record(r, "PAINT_ABBA"),
                    "log": r["log"], "runtime": find_record(r, "RUNTIME")}
                seq += 1
                r = run_harness("paint_paired_" + workload, paint_dex, jni["path"],
                                ["--mode", "paired", "--workload", workload,
                                 "--frames", str(args.frames), "--passes", str(args.passes),
                                 "--cpu-lib", jni["path"]],
                                out, seq, main_class=PAINT_MAIN)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("paint_paired", {})[workload] = {
                    "rc": r["rc"], "record": find_record(r, "PAINT_PAIRED"),
                    "passes": [x for x in parse_records(r["stdout"])
                               if x["_tag"] == "PAINT_PAIRED_PASS"],
                    "log": r["log"], "runtime": find_record(r, "RUNTIME")}

        # ------------------------------------------------ leg D: glyph atlas
        atlas = None
        if need_atlas:
            atlas = build_atlas_candidate(frozen, build, base_harness + paint_harness, out)
            record["build"]["atlas_javac"] = atlas["javac"]
            record["build"]["atlas_dex"] = atlas["dex"]
            record["atlas_candidate"] = {"classes": atlas["classes"], "steps": atlas["steps"]}

        if atlas is not None and args.mode in ("atlas", "atlasall"):
            atlas_dex = atlas["dex"]["dex"]
            for workload in ("full", "mixed", "full-attrs", "cjk"):
                seq += 1
                r = run_harness("atlas_equiv_" + workload, atlas_dex, jni["path"],
                                ["--mode", "equiv", "--workload", workload,
                                 "--frames", str(args.frames), "--cpu-lib", jni["path"]],
                                out, seq, main_class=PAINT_MAIN)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("atlas_equiv", {})[workload] = {
                    "rc": r["rc"], "record": find_record(r, "PAINT_EQUIV"),
                    "classes": find_record(r, "PAINT_CLASSES"),
                    "counters": find_record(r, "PAINT_COUNTS"),
                    "runtime": find_record(r, "RUNTIME"), "log": r["log"]}
            # Candidate-specific negative control: tiles without anti-alias.
            seq += 1
            r = run_harness("atlas_negctl_aa_full", atlas_dex, jni["path"],
                            ["--mode", "equiv", "--workload", "full",
                             "--frames", str(args.frames), "--cpu-lib", jni["path"],
                             "--mutation", "broken-bold-guard"],
                            out, seq, main_class=PAINT_MAIN)
            commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
            record.setdefault("atlas_negctl", {})["full"] = {
                "rc": r["rc"], "record": find_record(r, "PAINT_EQUIV"), "log": r["log"]}

        if atlas is not None and args.mode in ("atlascpu", "atlasall"):
            atlas_dex = atlas["dex"]["dex"]
            for workload in ("full", "mixed"):
                seq += 1
                r = run_harness("atlas_abba_" + workload, atlas_dex, jni["path"],
                                ["--mode", "abba", "--workload", workload,
                                 "--frames", str(args.frames), "--rounds", str(args.rounds),
                                 "--cpu-lib", jni["path"]],
                                out, seq, main_class=PAINT_MAIN)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("atlas_abba", {})[workload] = {
                    "rc": r["rc"],
                    "blocks": [x for x in parse_records(r["stdout"]) if x["_tag"] == "PAINT_BLOCK"],
                    "record": find_record(r, "PAINT_ABBA"), "log": r["log"]}
                seq += 1
                r = run_harness("atlas_paired_" + workload, atlas_dex, jni["path"],
                                ["--mode", "paired", "--workload", workload,
                                 "--frames", str(args.frames), "--passes", str(args.passes),
                                 "--cpu-lib", jni["path"]],
                                out, seq, main_class=PAINT_MAIN)
                commands.append({k: r[k] for k in ("label", "argv", "rc", "seconds", "log")})
                record.setdefault("atlas_paired", {})[workload] = {
                    "rc": r["rc"], "record": find_record(r, "PAINT_PAIRED"),
                    "passes": [x for x in parse_records(r["stdout"])
                               if x["_tag"] == "PAINT_PAIRED_PASS"], "log": r["log"]}

    except (UsageError, StageError) as exc:
        record["fatal"] = str(exc)
        (out / "summary.json").write_text(json.dumps(record, indent=2, sort_keys=True))
        print("FATAL\t" + str(exc))
        return 2

    # ------------------------------------------------------------ assertions
    failures = []

    def check(cond, message):
        if not cond:
            failures.append(message)

    for workload, entry in record.get("equiv", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "equiv %s rc=%d" % (workload, entry["rc"]))
        check(rec.get("result") == "OK", "equiv %s result=%s" % (workload, rec.get("result")))
        check(rec.get("differing_frames") == "0", "equiv %s differing_frames=%s" % (workload, rec.get("differing_frames")))

    for workload, entry in record.get("negctl", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "negctl %s rc=%d (mutation not detected)" % (workload, entry["rc"]))
        check(rec.get("result") == "MISMATCH", "negctl %s result=%s" % (workload, rec.get("result")))
        check(int(rec.get("differing_frames", "0")) >= 1, "negctl %s differing_frames=%s" % (workload, rec.get("differing_frames")))

    for workload, entry in record.get("paired", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "paired %s rc=%d" % (workload, entry["rc"]))
        check(rec.get("pixel_match") == "1", "paired %s pixel mismatch" % workload)
        check(int(rec.get("cpu_a_nanos", "0")) > 0, "paired %s cpu_a not positive" % workload)
        check(int(rec.get("cpu_b_nanos", "0")) > 0, "paired %s cpu_b not positive" % workload)
        if workload == "full":
            check(int(rec.get("skipped_rows", "-1")) == 0, "paired full skipped rows")
        else:
            check(int(rec.get("skipped_rows", "-1")) > 0, "paired mixed skipped no rows")

    measure = record.get("measure", {})
    if measure:
        for workload, entry in measure.items():
            check(entry["rc"] == 0, "measure %s rc=%d" % (workload, entry["rc"]))
            blocks = entry["blocks"]
            check(len(blocks) == args.rounds * 4,
                  "measure %s expected %d blocks, got %d" % (workload, args.rounds * 4, len(blocks)))
            hashes = {b["final_pixel_hash"] for b in blocks}
            check(len(hashes) == 1, "measure %s final hashes differ: %s" % (workload, hashes))
            for b in blocks:
                check(int(b["frames"]) == args.frames, "block frames mismatch")
                check(int(b["render_cpu_nanos"]) > 0, "block render_cpu not positive")
                check(int(b["block_cpu_nanos"]) > 0, "block cpu not positive")
                if b["leg"] == "A":
                    check(int(b["skipped_rows"]) == 0, "leg A skipped rows")
            b_skips = [int(b["skipped_rows"]) for b in blocks if b["leg"] == "B"]
            if workload == "full":
                check(all(s == 0 for s in b_skips), "full workload leg B skipped rows: %s" % b_skips)
            else:
                check(all(s > 0 for s in b_skips), "mixed workload leg B skipped no rows: %s" % b_skips)

    stages = record.get("stages", {})
    if stages:
        total_frames = args.passes * args.frames
        for label, entry in stages.items():
            rec = entry.get("record") or {}
            counts = entry.get("counts") or {}
            wl = entry.get("workload")
            check(entry["rc"] == 0, "stages %s rc=%d" % (label, entry["rc"]))
            # The gate that makes the numbers usable: byte-identical pixels vs
            # the uninstrumented baseline on every measured frame.
            check(rec.get("pixel_mismatch_frames") == "0",
                  "stages %s instrumentation changed pixels on %s frames"
                  % (label, rec.get("pixel_mismatch_frames")))
            check(int(rec.get("frames_total", "0")) == total_frames,
                  "stages %s frames_total=%s expected %d" % (label, rec.get("frames_total"), total_frames))
            total = int(rec.get("cpu_inst_nanos", "0"))
            median_pass = entry.get("median_pass") or {}
            per_pass = entry.get("per_pass") or []
            check(total > 0, "stages %s cpu_inst not positive" % label)
            # The determinism gates above are the hard ones. Phase *times* are
            # wall-clock deltas on a shared phone, so a single descheduled pass
            # can inflate any bucket; gate on the median pass of the run.
            coverage = median_pass.get("coverage")
            check(coverage is not None and 0.90 <= coverage <= 1.10,
                  "stages %s median-pass coverage=%s outside [0.90,1.10]" % (label, coverage))
            for p in per_pass:
                check(0.50 <= p["coverage"] <= 2.00,
                      "stages %s pass %d coverage %.3f out of sanity band"
                      % (label, p["pass"], p["coverage"]))
            probe = float(rec.get("probe_ratio", "nan"))
            check(0.85 <= probe <= 1.20, "stages %s probe_ratio=%.4f out of range" % (label, probe))
            cells = 80 * 24 * total_frames
            check(int(counts.get("cells", "-1")) == cells,
                  "stages %s cells=%s expected %d" % (label, counts.get("cells"), cells))
            check(int(counts.get("glyph_chars", "-1")) == cells,
                  "stages %s glyph_chars=%s expected %d" % (label, counts.get("glyph_chars"), cells))
            # ASCII-only full workload: every advance must be served by the
            # precomputed asciiMeasures table, never by Paint.measureText.
            check(int(counts.get("measure_ascii", "-1")) == cells,
                  "stages %s measure_ascii=%s expected %d" % (label, counts.get("measure_ascii"), cells))
            check(int(counts.get("measure_bmp_misses", "-1")) == 0, "stages %s bmp cache miss" % label)
            check(int(counts.get("measure_supp", "-1")) == 0, "stages %s supplementary measure" % label)
            if wl == "full":
                check(int(counts.get("draw_calls", "-1")) == cells, "stages %s draw_calls != cells" % label)
                check(int(counts.get("rect_bg_calls", "-1")) == cells, "stages %s rect_bg_calls != cells" % label)
                check(int(counts.get("rect_cursor_calls", "-1")) == total_frames,
                      "stages %s rect_cursor_calls=%s expected %d"
                      % (label, counts.get("rect_cursor_calls"), total_frames))
            elif wl is not None and wl.startswith("full-"):
                # Row-style control: ~1 run per row plus the cursor split, so
                # 24..27 calls per frame instead of 1920.
                calls = int(counts.get("draw_calls", "-1"))
                check(24 * total_frames <= calls <= 27 * total_frames,
                      "stages %s draw_calls=%s outside [24,27]x%d frames"
                      % (label, counts.get("draw_calls"), total_frames))
                check(int(counts.get("rect_bg_calls", "-1")) == calls,
                      "stages %s rect_bg_calls=%s != draw_calls=%d"
                      % (label, counts.get("rect_bg_calls"), calls))
            # fontWidthMismatch split accounting must follow the font: a true
            # monospace face never rescales, the proportional baseline face
            # rescales almost every cell.
            splits_font_width = int(counts.get("splits_font_width", "-1"))
            if entry.get("font") == FONT_MONO:
                check(splits_font_width == 0,
                      "stages %s mono font produced %d font-width splits"
                      % (label, splits_font_width))
            else:
                check(splits_font_width > cells // 2,
                      "stages %s proportional font produced only %d font-width splits"
                      % (label, splits_font_width))

    # ------------------------------------------------- leg C (paint state diff)
    paint_equiv = record.get("paint_equiv", {})
    paint_setters = {}
    for workload, entry in paint_equiv.items():
        rec = entry.get("record") or {}
        cls = entry.get("classes") or {}
        counts = entry.get("counters") or {}
        check(entry["rc"] == 0, "paint equiv %s rc=%d" % (workload, entry["rc"]))
        # The whole point of the renamed copy: two different implementations.
        check(cls.get("same_class") == "0",
              "paint equiv %s: both legs resolved to the same class" % workload)
        check(rec.get("result") == "OK", "paint equiv %s result=%s" % (workload, rec.get("result")))
        check(rec.get("differing_frames") == "0",
              "paint equiv %s differing_frames=%s" % (workload, rec.get("differing_frames")))
        # The helper must sit on every setter path: total attempts have to equal
        # what the baseline issues (5 per glyph run + 1 per drawn rect). An
        # INVISIBLE run skips the glyph block, so full-attrs is an upper bound.
        attempts = sum(int(counts.get(n + "_attempts", 0)) for n in PAINT_SETTERS)
        expected = 5 * int(counts.get("draw_text_runs", 0)) + int(counts.get("draw_rects", 0))
        if workload == "full-attrs":
            check(0 < attempts <= expected,
                  "paint equiv %s attempts=%d outside (0, %d]" % (workload, attempts, expected))
        else:
            check(attempts == expected,
                  "paint equiv %s attempts=%d != expected %d" % (workload, attempts, expected))
        if workload in ("full", "mixed"):
            # No attribute churn in these workloads: after the first run every
            # boolean setter must be served by the cache.
            bool_issued = sum(int(counts.get(n + "_issued", 0))
                              for n in ("bold", "underline", "skew", "strike"))
            check(bool_issued <= 4,
                  "paint equiv %s bool setters issued %d times, cache did not hold"
                  % (workload, bool_issued))
        paint_setters[workload] = summarise_paint_setters(counts, args.frames)

    guard = record.get("paint_negctl_guard", {})
    if guard:
        entry = guard.get("full-attrs") or {}
        rec = entry.get("record") or {}
        check(entry.get("rc") == 0, "paint negctl guard full-attrs rc=%s: broken bold guard NOT detected"
              % entry.get("rc"))
        check(rec.get("result") == "MISMATCH",
              "paint negctl guard full-attrs result=%s" % rec.get("result"))
        check(int(rec.get("differing_frames", "0")) >= 1,
              "paint negctl guard full-attrs differing_frames=%s" % rec.get("differing_frames"))
        # Documented expectation: on the plain truecolor workload bold never
        # toggles, so dropping the setter is a no-op there. Asserted, not ignored.
        full_entry = guard.get("full") or {}
        full_rec = full_entry.get("record") or {}
        check(full_rec.get("result") == "NO_MISMATCH",
              "paint negctl guard full: expected the documented no-op, got %s"
              % full_rec.get("result"))

    for workload, entry in record.get("paint_negctl_policy", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "paint negctl policy %s rc=%d (mutation not detected)"
              % (workload, entry["rc"]))
        check(rec.get("result") == "MISMATCH", "paint negctl policy %s result=%s"
              % (workload, rec.get("result")))

    paint_abba_summary = {}
    for workload, entry in record.get("paint_abba", {}).items():
        check(entry["rc"] == 0, "paint abba %s rc=%d" % (workload, entry["rc"]))
        blocks = entry["blocks"]
        rec = entry.get("record") or {}
        check(len(blocks) == args.rounds * 4,
              "paint abba %s expected %d blocks, got %d"
              % (workload, args.rounds * 4, len(blocks)))
        hashes = {b["final_pixel_hash"] for b in blocks}
        check(len(hashes) == 1, "paint abba %s final hashes differ: %s" % (workload, hashes))
        check(rec.get("distinct_hash_mismatches") == "0",
              "paint abba %s distinct_hash_mismatches=%s"
              % (workload, rec.get("distinct_hash_mismatches")))
        for b in blocks:
            check(int(b["frames"]) == args.frames, "paint abba %s block frames mismatch" % workload)
            check(int(b["render_cpu_nanos"]) > 0, "paint abba %s block cpu not positive" % workload)
            check(int(b["skipped_rows"]) == 0, "paint abba %s leg %s skipped rows"
                  % (workload, b["leg"]))
        paint_abba_summary[workload] = summarise_paint_abba(blocks)

    for workload, entry in record.get("paint_paired", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "paint paired %s rc=%d" % (workload, entry["rc"]))
        check(rec.get("pixel_match") == "1", "paint paired %s pixel mismatch" % workload)
        check(int(rec.get("cpu_a_nanos", "0")) > 0, "paint paired %s cpu_a not positive" % workload)
        check(int(rec.get("cpu_c_nanos", "0")) > 0, "paint paired %s cpu_c not positive" % workload)

    # ------------------------------------------------- leg D (glyph atlas)
    atlas_abba_summary = {}
    for workload, entry in record.get("atlas_equiv", {}).items():
        rec = entry.get("record") or {}
        cls = entry.get("classes") or {}
        check(entry["rc"] == 0, "atlas equiv %s rc=%d" % (workload, entry["rc"]))
        check(cls.get("same_class") == "0",
              "atlas equiv %s: both legs resolved to the same class" % workload)
        check(rec.get("result") == "OK", "atlas equiv %s result=%s" % (workload, rec.get("result")))
        check(rec.get("differing_frames") == "0",
              "atlas equiv %s differing_frames=%s" % (workload, rec.get("differing_frames")))
    for workload, entry in record.get("atlas_negctl", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "atlas negctl %s rc=%d" % (workload, entry["rc"]))
        check(rec.get("result") == "MISMATCH",
              "atlas negctl %s: no-AA tiles NOT detected" % workload)
        check(int(rec.get("differing_frames", "0")) >= 1,
              "atlas negctl %s differing_frames=%s" % (workload, rec.get("differing_frames")))
    for workload, entry in record.get("atlas_abba", {}).items():
        check(entry["rc"] == 0, "atlas abba %s rc=%d" % (workload, entry["rc"]))
        blocks = entry["blocks"]
        check(len(blocks) == args.rounds * 4,
              "atlas abba %s expected %d blocks, got %d" % (workload, args.rounds * 4, len(blocks)))
        hashes = {b["final_pixel_hash"] for b in blocks}
        check(len(hashes) == 1, "atlas abba %s final hashes differ: %s" % (workload, hashes))
        for b in blocks:
            check(int(b["render_cpu_nanos"]) > 0, "atlas abba %s block cpu not positive" % workload)
        atlas_abba_summary[workload] = summarise_paint_abba(blocks)
    for workload, entry in record.get("atlas_paired", {}).items():
        rec = entry.get("record") or {}
        check(entry["rc"] == 0, "atlas paired %s rc=%d" % (workload, entry["rc"]))
        check(rec.get("pixel_match") == "1", "atlas paired %s pixel mismatch" % workload)

    if record.get("atlas_equiv") or record.get("atlas_abba"):
        record["atlas_summary"] = {
            "equiv": {w: e.get("record") for w, e in record.get("atlas_equiv", {}).items()},
            "counters": {w: e.get("counters") for w, e in record.get("atlas_equiv", {}).items()},
            "abba_per_round": atlas_abba_summary,
            "paired": {w: e.get("record") for w, e in record.get("atlas_paired", {}).items()},
        }

    record["paint_summary"] = {
        "setters": paint_setters,
        "abba_per_round": paint_abba_summary,
        "paired": {w: e.get("record") for w, e in record.get("paint_paired", {}).items()},
        "equiv": {w: e.get("record") for w, e in paint_equiv.items()},
    }

    record["summary"] = summarise_measure(
        [b for e in measure.values() for b in e["blocks"]]) if measure else {}
    record["failures"] = failures
    record["verdict"] = "PASS" if not failures else "FAIL"
    (out / "summary.json").write_text(json.dumps(record, indent=2, sort_keys=True))

    # ------------------------------------------------------------- report
    build_rec = record["build"]
    main_java = build_rec.get("javac")
    main_dex = build_rec.get("dex")
    print("BUILD\tjavac_rc=%s\tsources=%s\tdex_sha256=%s\tdex_bytes=%s\tjni_sha256=%s"
          % (main_java["rc"] if main_java else "skipped",
             main_java["sources"] if main_java else "-",
             main_dex["sha256"] if main_dex else "skipped",
             main_dex["bytes"] if main_dex else "-",
             build_rec["jni"]["sha256"]))
    paint_build = build_rec.get("paint_dex")
    if paint_build:
        print("BUILD_PAINT\tjavac_rc=%d\tsources=%d\tdex_sha256=%s\tdex_bytes=%d"
              % (build_rec["paint_javac"]["rc"], build_rec["paint_javac"]["sources"],
                 paint_build["sha256"], paint_build["bytes"]))
    for workload, entry in record.get("equiv", {}).items():
        rec = entry.get("record") or {}
        print("EQUIV\t%s\trc=%d\tresult=%s\tdiffering_frames=%s\tskipped_rows=%s\tfinal=%s"
              % (workload, entry["rc"], rec.get("result"), rec.get("differing_frames"),
                 rec.get("skipped_rows"), rec.get("final_pixel_hash")))
    for workload, entry in record.get("negctl", {}).items():
        rec = entry.get("record") or {}
        print("NEGCTL\t%s\trc=%d\tresult=%s\tdiffering_frames=%s\tfirst_frame=%s"
              % (workload, entry["rc"], rec.get("result"), rec.get("differing_frames"),
                 rec.get("first_frame")))
    for workload, entry in record.get("paired", {}).items():
        rec = entry.get("record") or {}
        print("PAIRED\t%s\trc=%d\tratio=%.6f\tskipped_rows=%s\tpixel_match=%s"
              % (workload, entry["rc"], float(rec.get("ratio_b_over_a", "nan")),
                 rec.get("skipped_rows"), rec.get("pixel_match")))
    for workload, entry in record["summary"].items():
        for rnd in entry["per_round"]:
            print("ROUND\t%s\tround=%d\trender_cpu_ratio=%.6f\tblock_cpu_ratio=%.6f"
                  "\tb_skipped_rows=%d\ta_ms=%.3f\tb_ms=%.3f"
                  % (workload, rnd["round"], rnd["render_cpu_ratio_b_over_a"],
                     rnd["block_cpu_ratio_b_over_a"], rnd["b_skipped_rows"],
                     rnd["a_render_cpu_nanos_mean"] / 1e6,
                     rnd["b_render_cpu_nanos_mean"] / 1e6))
    for workload, entry in record.get("stages", {}).items():
        rec = entry.get("record") or {}
        counts = entry.get("counts") or {}
        mp = entry.get("median_pass") or {}
        print("STAGES\t%s\trc=%d\tpasses=%s\tmedian_pass=%s\tcpu_ref_ms=%.3f\tcpu_inst_ms=%.3f"
              "\tcoverage=%.4f\tprobe_ratio=%s\tdraw_calls=%s\tcells=%s"
              "\tpixel_mismatch_frames=%s\tclock_pair_ns=%s"
              % (workload, entry["rc"], rec.get("passes"), mp.get("pass"),
                 int(mp.get("cpu_ref_nanos", 0)) / 1e6, int(mp.get("cpu_inst_nanos", 0)) / 1e6,
                 mp.get("coverage", float("nan")), rec.get("probe_ratio"),
                 counts.get("draw_calls"), counts.get("cells"),
                 rec.get("pixel_mismatch_frames"), rec.get("clock_pair_nanos")))
        for name, rng in entry["share_ranges"].items():
            phase = entry["phases"][name]
            nanos = mp["phase_nanos"][name]
            occ = int(phase.get("occurrences", "0"))
            # Java aggregates occurrences over every pass; phase nanos here are
            # the median pass only, so scale the denominator to one pass.
            occ_pass = occ // max(1, len(entry.get("per_pass") or [1]))
            print("STAGE_PHASE\t%s\t%s\tms=%.3f\tns_each=%.1f\tshare=%.4f"
                  "\tshare_min=%.4f\tshare_max=%.4f\tcount=%s"
                  % (workload, name, nanos / 1e6,
                     (nanos / occ_pass) if occ_pass else float("nan"),
                     rng["median"], rng["min"], rng["max"], phase["count"]))
    for workload, entry in record.get("paint_equiv", {}).items():
        rec = entry.get("record") or {}
        print("PAINT_EQUIV\t%s\trc=%d\tresult=%s\tdiffering_frames=%s\tfinal=%s"
              % (workload, entry["rc"], rec.get("result"), rec.get("differing_frames"),
                 rec.get("final_pixel_hash")))
    for workload, entry in record.get("paint_negctl_guard", {}).items():
        rec = entry.get("record") or {}
        print("PAINT_NEGCTL_GUARD\t%s\trc=%d\tresult=%s\tdiffering_frames=%s\tfirst_frame=%s"
              % (workload, entry["rc"], rec.get("result"), rec.get("differing_frames"),
                 rec.get("first_frame")))
    for workload, entry in record.get("paint_negctl_policy", {}).items():
        rec = entry.get("record") or {}
        print("PAINT_NEGCTL_POLICY\t%s\trc=%d\tresult=%s\tdiffering_frames=%s"
              % (workload, entry["rc"], rec.get("result"), rec.get("differing_frames")))
    for workload, rounds in record["paint_summary"]["abba_per_round"].items():
        for rnd in rounds:
            print("PAINT_ROUND\t%s\tround=%d\tratio_c_over_a=%.6f\tblock_ratio=%.6f"
                  "\ta_ms=%.3f\tc_ms=%.3f"
                  % (workload, rnd["round"], rnd["render_cpu_ratio_c_over_a"],
                     rnd["block_cpu_ratio_c_over_a"],
                     rnd["a_render_cpu_nanos_mean"] / 1e6,
                     rnd["c_render_cpu_nanos_mean"] / 1e6))
    for workload, entry in record.get("paint_paired", {}).items():
        rec = entry.get("record") or {}
        print("PAINT_PAIRED\t%s\trc=%d\tratio_c_over_a=%.6f\tpixel_match=%s"
              % (workload, entry["rc"], float(rec.get("ratio_c_over_a", "nan")),
                 rec.get("pixel_match")))
    for workload, s in record["paint_summary"]["setters"].items():
        print("PAINT_SETTERS\t%s\tbool_attempts_per_frame=%.1f\tbool_saved_per_frame=%.1f"
              "\tcolor_saved_per_frame=%.1f\ttotal_saved_per_frame=%.1f"
              "\tbool_hit_ratio=%.4f"
              % (workload, s["bool_attempts_per_frame"], s["bool_saved_per_frame"],
                 s["color_saved_per_frame"], s["total_saved_per_frame"],
                 (s["bool_saved_per_frame"] / s["bool_attempts_per_frame"])
                 if s["bool_attempts_per_frame"] else float("nan")))
    for failure in failures:
        print("FAIL\t" + failure)
    print("VERDICT\t%s\tout=%s" % (record["verdict"], out))
    return 0 if not failures else 1


if __name__ == "__main__":
    sys.exit(main())
