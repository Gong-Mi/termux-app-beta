#!/usr/bin/env python3
"""Strictly verify a complete ART ABBA+AA receipt and recompute paired CPU results.
This validates measured records, not installed-app performance or input-to-present.
"""
import argparse
import copy
import hashlib
import importlib.util
import json
from pathlib import Path
import random
import statistics

SPEC = importlib.util.spec_from_file_location('local_art_perf_run', Path(__file__).with_name('run.py'))
RUNNER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUNNER)


def interval(values, seed=26031, count=10000):
    rng = random.Random(seed)
    samples = sorted(statistics.median(rng.choices(values, k=len(values))) for _ in range(count))
    return [samples[int((count-1)*0.025)], samples[int((count-1)*0.975)]]


def verify(entries, check_files=True, artifact_root=None):
    bench = [e for e in entries if e.get('kind') == 'bench']
    cache = [e for e in entries if e.get('kind') == 'cache']
    metas = [e for e in entries if e.get('kind') == 'meta']
    if len(metas) != 1 or not bench or len(cache) != 1:
        raise ValueError('missing/duplicate measurement completion, bench, or cache record')
    header = metas[0].get('meta', {})
    if header.get('formal_measurement') is not True:
        raise ValueError('not a completed measurement series')
    blocks = metas[0].get('blocks', [])
    if not blocks or [b.get('block') for b in blocks] != list(range(len(blocks))):
        raise ValueError('missing or duplicated block identities')
    sequence = ['A', 'B', 'B', 'A', 'A', 'A']
    if any(b.get('sequence') != sequence for b in blocks) or len(bench) != len(blocks)*6:
        raise ValueError('incomplete ABBA+AA roster')
    if [b.get('run', {}).get('run_index') for b in bench] != list(range(len(bench))):
        raise ValueError('missing/duplicate/reordered run identities')
    from types import SimpleNamespace
    args = SimpleNamespace(workload_bytes=header.get('workload_bytes'))
    raw = []
    for i, b in enumerate(bench):
        if b.get('meta') != header:
            raise ValueError('source/workload/runtime metadata changed during measurement')
        rec = b['run']
        layer = sequence[i % 6]
        if rec.get('layer') != layer:
            raise ValueError('wrong actual ABBA+AA execution order')
        RUNNER.validate_bench(rec, layer, args, header.get('workload_sha256'))
        raw.append(rec['result'])
    if cache[0].get('meta') != header:
        raise ValueError('cache identity differs from throughput series')
    RUNNER.validate_cache(cache[0]['run'])
    if len({r['transcript_sha256'] for r in raw}) != 1:
        raise ValueError('final consumed transcript differs across runs')
    if check_files:
        for key, sha_key in [('workload','workload_sha256')]:
            path = (Path(artifact_root) / Path(header[key]).name) if artifact_root else Path(header[key])
            if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != header[sha_key]:
                raise ValueError('referenced measured input missing or changed: ' + str(path))
    ratios, placebo, a_cpu, b_cpu, paired = [], [], [], [], []
    for block, declared in enumerate(blocks):
        rs = raw[block*6:block*6+6]
        cpu = [r['process_cpu_nanos'] for r in rs]
        wall = [r['wall_nanos'] for r in rs]
        if declared.get('cpu_nanos') != cpu or declared.get('wall_nanos') != wall or declared.get('transcript_sha_equal') is not True:
            raise ValueError('block summary contradicts individual raw runs')
        ratio = (cpu[1]+cpu[2])/(cpu[0]+cpu[3])
        aa = cpu[5]/cpu[4]
        ratios.append(ratio); placebo.append(aa)
        a_cpu += [cpu[0], cpu[3]]; b_cpu += [cpu[1], cpu[2]]
        paired.append({'block':block, 'worker_to_direct_cpu_ratio':ratio, 'AA_cpu_ratio':aa,
                       'cpu_nanos':cpu, 'wall_nanos':wall})
    r = cache[0]['run']['result']
    result = {
        'status':'COMPLETE_MEASURED', 'source_ref':header['rev_resolved'],
        'workload_sha256':header['workload_sha256'], 'workload_bytes_each_run':header['workload_bytes'],
        'jit':header['jit'], 'runs':len(raw), 'blocks':len(blocks),
        'comparison':'current direct parser vs current worker pipeline, NOT an optimization speedup',
        'direct_cpu_ms_median_ABBA':statistics.median(a_cpu)/1e6,
        'worker_cpu_ms_median_ABBA':statistics.median(b_cpu)/1e6,
        'direct_MB_per_cpu_second_median_ABBA':statistics.median(header['workload_bytes']*1e3/x for x in a_cpu),
        'worker_MB_per_cpu_second_median_ABBA':statistics.median(header['workload_bytes']*1e3/x for x in b_cpu),
        'worker_to_direct_cpu_ratio_median':statistics.median(ratios),
        'worker_to_direct_cpu_ratio_bootstrap_ci95':interval(ratios),
        'AA_cpu_ratio_median':statistics.median(placebo), 'AA_cpu_ratio_bootstrap_ci95':interval(placebo),
        'paired_blocks':paired,
        'final_transcript_sha256':raw[0]['transcript_sha256'],
        'worker_append_commands':[x['append_commands'] for x in raw if x['layer']=='B'],
        'worker_snapshot_ms_wall':[x['metrics_snapshot_nanos_wall']/1e6 for x in raw if x['layer']=='B'],
        'cache':{'scenarios':r['scenarios'], 'total_reused_rows':r['total_reused_rows'],
                 'total_new_rows':r['total_new_rows'], 'immutability_mismatches':r['immutability_mismatches']},
        'limits':['bare ART with JIT disabled; not installed beta ART/AOT identity',
                  'A: 4KiB append calls; B: production 64KiB queue/32KiB batch/64KiB receive',
                  'B timing includes producer/consumer/GC and bounded stop/join, not only parser',
                  'four independent ABBA blocks when default parent batch is used; CI remains sample-limited',
                  'cache timings are single-pass wall values; only row identity/copy counts are deterministic',
                  'no real PTY, UI, GPU or present evidence']}
    return result


def self_test(entries, artifact_root=None):
    verify(entries, artifact_root=artifact_root)
    cases = {}
    corrupt = copy.deepcopy(entries); corrupt.pop(next(i for i,x in enumerate(corrupt) if x.get('kind')=='bench'))
    cases['missing_run'] = corrupt
    corrupt = copy.deepcopy(entries); corrupt[0]['run']['rc']=-6; cases['failed_art'] = corrupt
    corrupt = copy.deepcopy(entries); next(x for x in corrupt if x.get('kind')=='cache')['run']['result']['all_expectations_ok']=False
    cases['false_cache_green']=corrupt
    corrupt = copy.deepcopy(entries); next(x for x in corrupt if x.get('kind')=='meta')['blocks'][0]['cpu_nanos'][0]+=1
    cases['false_block_summary']=corrupt
    corrupt = copy.deepcopy(entries); next(x for x in corrupt if x.get('kind')=='bench')['run']['result']['transcript_sha256']='f'*64
    cases['consumed_output_mismatch']=corrupt
    for name, value in cases.items():
        try:
            verify(value, artifact_root=artifact_root)
        except ValueError:
            continue
        raise AssertionError('false-green verifier: ' + name)
    return {'positive_real_receipt':'PASS', 'rejected_corruptions':sorted(cases)}


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('jsonl', type=Path)
    p.add_argument('--json', type=Path)
    p.add_argument('--self-test', action='store_true')
    args=p.parse_args()
    entries=[json.loads(line) for line in args.jsonl.read_text().splitlines() if line.strip()]
    result=verify(entries, artifact_root=args.jsonl.resolve().parent)
    if args.self_test: result['verifier_self_test']=self_test(entries, artifact_root=args.jsonl.resolve().parent)
    if args.json:
        if args.json.exists(): raise ValueError('refusing to overwrite existing verification receipt')
        args.json.write_text(json.dumps(result,ensure_ascii=False,indent=2)+'\n')
    print(json.dumps(result,ensure_ascii=False,indent=2))


if __name__=='__main__':
    main()
