#!/usr/bin/env python3
"""Parse tools/local-art-perf JSONL runs into per-run raw values + bootstrap CIs.

Usage:
  parse.py <runs.jsonl> [--json out.json] [--resamples 10000] [--seed 12345]

Rules:
  * Every raw CPU/wall value is printed, never only aggregates.
  * Bootstrap CI is over the *median*; it is meaningless with n<3 and the
    output says so explicitly.
  * The output states whether the file came from calibrate (not a formal
    measurement) or measure mode.
"""

import argparse
import json
import random
import statistics
import sys


def load(path):
    entries = []
    with open(path) as f:
        for line in f:
            line = line.strip()
            if line:
                entries.append(json.loads(line))
    return entries


def bootstrap_median_ci(values, resamples, seed):
    if len(values) < 3:
        return None
    rnd = random.Random(seed)
    medians = []
    n = len(values)
    for _ in range(resamples):
        sample = [values[rnd.randrange(n)] for _ in range(n)]
        medians.append(statistics.median(sample))
    medians.sort()
    lo = medians[int(0.025 * (len(medians) - 1))]
    hi = medians[int(0.975 * (len(medians) - 1))]
    return [lo, hi]


def summarize(values, resamples, seed):
    if not values:
        return {}
    out = {
        "n": len(values),
        "min": min(values),
        "median": statistics.median(values),
        "max": max(values),
        "bootstrap_ci95_median": bootstrap_median_ci(values, resamples, seed),
    }
    if len(values) < 3:
        out["ci_note"] = "n<3: no CI"
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("jsonl")
    ap.add_argument("--json")
    ap.add_argument("--resamples", type=int, default=10000)
    ap.add_argument("--seed", type=int, default=12345)
    args = ap.parse_args()

    entries = load(args.jsonl)
    formal_verification = None
    if any(e.get("meta", {}).get("formal_measurement") is True for e in entries):
        from verify import verify
        from pathlib import Path
        formal_verification = verify(entries, artifact_root=Path(args.jsonl).resolve().parent)
    benches = [e for e in entries if e.get("kind") == "bench" and e.get("run", {}).get("result")]
    caches = [e for e in entries if e.get("kind") == "cache" and e.get("run", {}).get("result")]
    if not benches:
        raise SystemExit("no bench records in " + args.jsonl)

    header = benches[0]["meta"]
    formal = bool(header.get("formal_measurement"))
    print("SOURCE\t%s" % args.jsonl)
    print("HEADER\trev=%s\tworkload_sha256=%s\tbytes=%d\tframe_bytes=%d\tjit=%s\tformal_measurement=%s"
          % (header.get("rev_resolved", "")[:12], header.get("workload_sha256", ""),
             header.get("workload_bytes", 0), header.get("frame_bytes", 0),
             header.get("jit"), formal))
    if not formal:
        print("NOTE\tcalibration run only: single bounded pass, NOT a formal throughput measurement")
    print("NOTE\tbare ART with JIT disabled and -Xnoimage-dex2oat; not an installed-app AOT/JIT form."
          " Do not extrapolate to on-device/online speed.")

    shas = {b["run"]["result"].get("workload_sha256") for b in benches}
    sizes = {b["run"]["result"].get("workload_bytes") for b in benches}
    if len(shas) != 1 or len(sizes) != 1:
        print("ERROR\tworkload identity differs across runs: shas=%s sizes=%s" % (sorted(shas), sorted(sizes)))
        sys.exit(2)
    print("IDENTITY\tworkload_sha256=%s\tbytes=%d" % (shas.pop(), sizes.pop()))

    rows = []
    for b in benches:
        r = b["run"]["result"]
        rows.append({
            "run_index": b["run"].get("run_index"),
            "layer": r.get("layer"),
            "cpu_ns": r.get("process_cpu_nanos"),
            "user_cpu_ns": r.get("process_user_cpu_nanos"),
            "system_cpu_ns": r.get("process_system_cpu_nanos"),
            "cpu_split_status": r.get("cpu_split_status"),
            "wall_ns": r.get("wall_nanos"),
            "cpu_util": r.get("cpu_utilization"),
            "mbps_cpu": (r.get("bytes_per_cpu_second") or 0) / 1e6,
            "append_commands": r.get("append_commands"),
            "published_frames": r.get("published_frames"),
            "snapshot_ns": r.get("metrics_snapshot_nanos_wall"),
            "read_ns": r.get("metrics_read_nanos_wall"),
            "append_ns": r.get("metrics_append_nanos_wall"),
            "frames_consumed": r.get("frames_consumed"),
            "frames_dropped": r.get("frames_dropped"),
            "transcript_sha256": r.get("transcript_sha256"),
            "cpu_source": r.get("cpu_source"),
            "art_pid": r.get("art_pid"),
            "uid": r.get("uid"),
            "perf_event_paranoid": r.get("perf_event_paranoid"),
            "instructions_status": r.get("instructions_status"),
            "instructions_count": r.get("instructions_count"),
            "instructions_thread_count": r.get("instructions_thread_count"),
            "minor_page_faults": r.get("minor_page_faults"),
            "major_page_faults": r.get("major_page_faults"),
            "page_faults_status": r.get("page_faults_status"),
            "vmhwm_kb": r.get("vmhwm_kb"),
            "vmhwm_status": r.get("vmhwm_status"),
            "vmhwm_reset": r.get("vmhwm_reset"),
            "java_heap_status": r.get("java_heap_status"),
            "java_heap_allocated_bytes": r.get("java_heap_allocated_bytes"),
            "java_gc_count": r.get("java_gc_count"),
        })
        print("RUN\tidx=%s\tlayer=%s\tcpu_ns=%s\twall_ns=%s\tcpu_ms=%.1f\twall_ms=%.1f\tMBps_cpu=%.3f"
              "\tutil=%.3f\tappend=%s\tpublished=%s\tsnapshot_ns=%s\tread_ns=%s\tappend_ns=%s"
              "\tconsumed=%s\tdropped=%s\tsha=%s\tcpu_source=%s"
              % (rows[-1]["run_index"], rows[-1]["layer"], rows[-1]["cpu_ns"], rows[-1]["wall_ns"],
                 (rows[-1]["cpu_ns"] or 0) / 1e6, (rows[-1]["wall_ns"] or 0) / 1e6,
                 rows[-1]["mbps_cpu"], rows[-1]["cpu_util"] or 0,
                 rows[-1]["append_commands"], rows[-1]["published_frames"],
                 rows[-1]["snapshot_ns"], rows[-1]["read_ns"], rows[-1]["append_ns"],
                 rows[-1]["frames_consumed"], rows[-1]["frames_dropped"],
                 (rows[-1]["transcript_sha256"] or "")[:16], rows[-1]["cpu_source"]))
        print("METRICS idx=%s uid=%s paranoid=%s instructions=%s (%s; threads=%s) VmHWM_kB=%s (reset=%s) minor_faults=%s major_faults=%s java_alloc_bytes=%s gc_count=%s"
              % (rows[-1]["run_index"], rows[-1]["uid"], rows[-1]["perf_event_paranoid"],
                 rows[-1]["instructions_count"], rows[-1]["instructions_status"],
                 rows[-1]["instructions_thread_count"], rows[-1]["vmhwm_kb"], rows[-1]["vmhwm_reset"],
                 rows[-1]["minor_page_faults"], rows[-1]["major_page_faults"],
                 rows[-1]["java_heap_allocated_bytes"], rows[-1]["java_gc_count"]))

    summary = {"source": args.jsonl, "formal_measurement": formal, "header": header, "layers": {},
               "runs": rows}
    if formal_verification is not None:
        summary["formal_verification"] = formal_verification
    for layer in sorted({r["layer"] for r in rows}):
        group = [r for r in rows if r["layer"] == layer]
        cpu = [r["cpu_ns"] for r in group if r["cpu_ns"] is not None and r["cpu_ns"] >= 0]
        wall = [r["wall_ns"] for r in group if r["wall_ns"] is not None]
        mbps = [r["mbps_cpu"] for r in group]
        util = [r["cpu_util"] for r in group if r["cpu_util"] is not None]
        metric_specs = {
            "process_user_cpu_nanos": ("cpu_split_status", "available"),
            "process_system_cpu_nanos": ("cpu_split_status", "available"),
            "instructions_count": ("instructions_status", "available"),
            "vmhwm_kb": ("vmhwm_status", "available"),
            "minor_page_faults": ("page_faults_status", "available"),
            "major_page_faults": ("page_faults_status", "available"),
            "java_heap_allocated_bytes": ("java_heap_status", "available"),
            "java_gc_count": ("java_heap_status", "available"),
        }
        measured_metrics = {}
        for metric, (status_key, available_status) in metric_specs.items():
            values = [r[metric] for r in group if r.get(status_key) == available_status
                      and isinstance(r.get(metric), (int, float))]
            measured_metrics[metric] = {
                "status": "available" if values else "unavailable; no conclusion",
                "values": summarize(values, args.resamples, args.seed) if values else None,
            }
        layer_summary = {
            "n": len(group),
            "cpu_ns": summarize(cpu, args.resamples, args.seed),
            "wall_ns": summarize(wall, args.resamples, args.seed),
            "mbps_cpu": summarize(mbps, args.resamples, args.seed),
            "cpu_utilization": summarize(util, args.resamples, args.seed),
            "metrics": measured_metrics,
        }
        summary["layers"][layer] = layer_summary
        print("LAYER\t%s\tn=%d\tcpu_ms_median=%.1f\tcpu_ms_min=%.1f\tcpu_ms_max=%.1f"
              "\tMBps_cpu_median=%.3f\tMBps_cpu_ci95=%s"
              % (layer, len(group), layer_summary["cpu_ns"]["median"] / 1e6,
                 layer_summary["cpu_ns"]["min"] / 1e6, layer_summary["cpu_ns"]["max"] / 1e6,
                 layer_summary["mbps_cpu"]["median"], layer_summary["mbps_cpu"]["bootstrap_ci95_median"]))
        for metric, data in measured_metrics.items():
            metric_stats = data["values"]
            print("METRIC_SUMMARY layer=%s metric=%s status=%s median=%s min=%s max=%s"
                  % (layer, metric, data["status"],
                     metric_stats["median"] if metric_stats is not None else None,
                     metric_stats["min"] if metric_stats is not None else None,
                     metric_stats["max"] if metric_stats is not None else None))

    self_check_summaries = [e.get("summary") for e in entries if e.get("kind") == "self_check_summary"]
    if self_check_summaries:
        summary["instruction_self_check"] = self_check_summaries[-1]
        print("INSTRUCTION_SELF_CHECK " + json.dumps(self_check_summaries[-1], sort_keys=True))

    # ABBA / AA placebo diagnostics, only when a measure block layout is present.
    meta_records = [e for e in entries if e.get("kind") == "meta"]
    blocks = meta_records[-1].get("blocks") if meta_records else None
    if blocks:
        summary["blocks"] = blocks
        for block in blocks:
            seq = block["sequence"]
            cpu = block["cpu_nanos"]
            if len(seq) == len(cpu) and len(seq) >= 6:
                a1, b1, b2, a2, a3, a4 = cpu[0], cpu[1], cpu[2], cpu[3], cpu[4], cpu[5]
                print("BLOCK_DRIFT\tblock=%d\tA2_vs_A1=%+.2f%%\tB2_vs_B1=%+.2f%%\tA_placebo_a4_vs_a2=%+.2f%%"
                      % (block["block"],
                         100.0 * (a2 - a1) / a1, 100.0 * (b2 - b1) / b1, 100.0 * (a4 - a2) / a2))
    a_runs = [r for r in rows if r["layer"] == "A"]
    if len(a_runs) >= 2:
        print("PLACEBO_DIAG\tdeltas_between_A_runs_pct=%s"
              % ["%.2f" % (100.0 * (a_runs[i]["cpu_ns"] - a_runs[i - 1]["cpu_ns"]) / a_runs[i - 1]["cpu_ns"])
                 for i in range(1, len(a_runs)) if a_runs[i - 1]["cpu_ns"]])
    a_shas = {r["transcript_sha256"] for r in rows if r["layer"] == "A"}
    b_shas = {r["transcript_sha256"] for r in rows if r["layer"] == "B"}
    if a_shas and b_shas:
        ok = a_shas == b_shas
        print("CHECK\ttranscript_sha_A_eq_B\t%s" % ("PASS" if ok else "FAIL"))
        summary["checks"] = {"transcript_sha_A_eq_B": ok}
        if not ok:
            sys.exit(2)

    if caches:
        for c in caches:
            r = c["run"]["result"]
            print("CACHE\tlabel=%s\treused=%d\tnew=%d\tutf16=%d\tbytes=%d\tcontent_match=%s"
                  "\texpect_ok=%s\timmutability_mismatches=%d"
                  % (r.get("label"), r["total_reused_rows"], r["total_new_rows"],
                     r["total_copied_utf16_chars"], r["total_copied_bytes"],
                     r["all_content_matches_fresh_copy"], r["all_expectations_ok"],
                     r["immutability_mismatches"]))
            summary.setdefault("cache", []).append(r)

    if args.json:
        with open(args.json, "w") as f:
            json.dump(summary, f, indent=2, sort_keys=True)
        print("JSON\t" + args.json)


if __name__ == "__main__":
    main()
