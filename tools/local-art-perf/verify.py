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
import zipfile

SPEC = importlib.util.spec_from_file_location('local_art_perf_run', Path(__file__).with_name('run.py'))
RUNNER = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(RUNNER)

# The two A runs at the ends of an A B B A A A block must agree within this
# gross-drift tolerance. It is a sentinel, not a precision claim: it sits above
# the observed A-run repeatability and below the A/B effect size being studied.
AA_DRIFT_TOLERANCE = 0.03


def interval(values, seed=26031, count=10000):
    rng = random.Random(seed)
    samples = sorted(statistics.median(rng.choices(values, k=len(values))) for _ in range(count))
    return [samples[int((count-1)*0.025)], samples[int((count-1)*0.975)]]


def metric_summary(values):
    if not values:
        return None
    return {
        'n':len(values), 'min':min(values), 'median':statistics.median(values), 'max':max(values),
        'bootstrap_ci95_median':interval(values) if len(values) >= 3 else None,
    }


def validate_launch_record(rec, artifact_root=None, check_files=True):
    required = ('runtime_dir', 'android_data', 'dalvik_cache', 'tmpdir', 'java_io_tmpdir',
                'ld_preload_inherited', 'uid', 'perf_event_paranoid', 'receipt_path', 'argv')
    if any(key not in rec for key in required):
        raise ValueError('ART launch record is missing isolation/provenance fields')
    if rec['ld_preload_inherited'] is not False:
        raise ValueError('ART child must not inherit LD_PRELOAD')
    if not isinstance(rec['uid'], int) or rec['uid'] < 0:
        raise ValueError('invalid launch uid')
    if rec['perf_event_paranoid'] is not None and not isinstance(rec['perf_event_paranoid'], int):
        raise ValueError('invalid launch perf_event_paranoid')
    if rec['dalvik_cache'] != str(Path(rec['android_data']) / 'dalvik-cache'):
        raise ValueError('dalvik-cache is not isolated beneath this run ANDROID_DATA')
    if rec['tmpdir'] != rec['java_io_tmpdir']:
        raise ValueError('TMPDIR and java.io.tmpdir differ')
    argv = rec.get('art_argv', rec['argv'])
    try:
        cp_index = argv.index('-cp')
        classpath = argv[cp_index + 1]
    except (ValueError, IndexError, TypeError):
        raise ValueError('ART launch is missing a classpath container')
    if not classpath.endswith('.jar') or classpath.endswith('.dex'):
        raise ValueError('ART classpath must be a jar/zip container, not raw classes.dex')
    if '-Djava.io.tmpdir=' + rec['java_io_tmpdir'] not in argv:
        raise ValueError('ART argv does not bind its isolated java.io.tmpdir')
    if check_files and artifact_root is not None:
        root = Path(artifact_root).resolve()
        classpath_path = Path(classpath).resolve()
        try:
            classpath_path.relative_to(root)
        except ValueError:
            raise ValueError('ART JAR classpath escaped the evidence root')
        if not classpath_path.is_file():
            raise ValueError('ART JAR classpath file is missing: ' + str(classpath_path))
        try:
            with zipfile.ZipFile(classpath_path) as archive:
                dex = archive.read('classes.dex')
        except (OSError, KeyError, zipfile.BadZipFile):
            raise ValueError('ART classpath is not a readable ZIP/JAR containing classes.dex')
        if len(dex) < 8 or dex[:3] != b'dex' or dex[3] != 10 or dex[7] != 0:
            raise ValueError('ART JAR does not contain a valid DEX header')
        runtime_dir = Path(rec['runtime_dir']).resolve()
        try:
            runtime_dir.relative_to(root)
        except ValueError:
            raise ValueError('ART runtime isolation directory escaped the evidence root')
        if not runtime_dir.is_dir() or not Path(rec['android_data']).is_dir() or not Path(rec['tmpdir']).is_dir():
            raise ValueError('ART run isolation directories are missing')
        recorded_path = Path(rec['receipt_path']).resolve()
        try:
            relative_receipt = recorded_path.relative_to(root)
        except ValueError:
            raise ValueError('ART receipt path escaped the evidence root')
        path = root / relative_receipt
        if not path.is_file():
            raise ValueError('ART result receipt file is missing: ' + str(path))
        text = path.read_text(encoding='utf-8')
        if 'receipt' in rec:
            lines = text.splitlines()
            if (text != rec['receipt'] or len(lines) < 2 or lines[0] != 'TERMUX_ART_CANARY_MAIN_OK' or
                    not lines[1].startswith('java=Dalvik ')):
                raise ValueError('canary receipt file does not contain its recorded named main marker')
        else:
            parsed, count = RUNNER.read_json_receipt(str(path))
            if count != 1 or parsed != rec.get('result'):
                raise ValueError('ART result receipt file does not match JSONL run result')


def verify(entries, check_files=True, artifact_root=None):
    bench = [e for e in entries if e.get('kind') == 'bench']
    cache = [e for e in entries if e.get('kind') == 'cache']
    metas = [e for e in entries if e.get('kind') == 'meta']
    canaries = [e for e in entries if e.get('kind') == 'canary']
    self_checks = [e for e in entries if e.get('kind') == 'self_check']
    if len(metas) != 1 or not bench or len(cache) != 1 or len(canaries) != 1:
        raise ValueError('missing/duplicate measurement completion, canary, bench, or cache record')
    header = metas[0].get('meta', {})
    canary = canaries[0].get('run', {})
    if canary.get('rc') != 0 or canary.get('uid') != header.get('uid'):
        raise ValueError('same-UID ART startup canary did not pass')
    launch_records = [canary] + [item.get('run', {}) for item in self_checks + bench + cache]
    for launch in launch_records:
        validate_launch_record(launch, artifact_root=artifact_root, check_files=check_files)
    backend = header.get('instruction_backend', 'direct')
    for launch in launch_records:
        supervisor = launch.get('root_supervisor')
        if backend != 'root-supervisor':
            if supervisor is not None:
                raise ValueError('direct measurement contains root supervisor residue')
            continue
        if not isinstance(supervisor, dict):
            raise ValueError('root measurement is missing an actual supervisor receipt')
        if (supervisor.get('child_uid') != header.get('uid') or
                supervisor.get('child_gid') != header.get('uid') or
                supervisor.get('no_new_privs') != 1 or supervisor.get('cap_eff') != 0 or
                supervisor.get('cpu') != header.get('perf_cpu') or
                supervisor.get('affinity_locked') is not True or
                supervisor.get('timed_out') is not False or
                supervisor.get('protocol_error') != 0 or launch.get('cleanup_rc') != 0):
            raise ValueError('supervisor identity, CPU, timeout, or cleanup contract failed')
    if len({launch['runtime_dir'] for launch in launch_records}) != len(launch_records):
        raise ValueError('ART runs share runtime isolation directories')
    if len({launch['android_data'] for launch in launch_records}) != len(launch_records):
        raise ValueError('ART runs share ANDROID_DATA')
    if len({launch['tmpdir'] for launch in launch_records}) != len(launch_records):
        raise ValueError('ART runs share TMPDIR/java.io.tmpdir')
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
    instruction_ratios, a_instructions, b_instructions = [], [], []
    user_ratios, system_ratios, a_user, b_user, a_system, b_system = [], [], [], [], [], []
    for block, declared in enumerate(blocks):
        rs = raw[block*6:block*6+6]
        cpu = [r['process_cpu_nanos'] for r in rs]
        wall = [r['wall_nanos'] for r in rs]
        user = [r['process_user_cpu_nanos'] for r in rs]
        system = [r['process_system_cpu_nanos'] for r in rs]
        instruction_counts = [r['instructions_count'] for r in rs]
        instruction_statuses = [r['instructions_status'] for r in rs]
        aa_drift = cpu[5]/cpu[0]
        aa_adjacent = cpu[5]/cpu[4]
        if (declared.get('cpu_nanos') != cpu or declared.get('wall_nanos') != wall or
                declared.get('aa_drift_cpu_ratio') != aa_drift or
                declared.get('aa_adjacent_cpu_ratio') != aa_adjacent or
                declared.get('instructions_count') != instruction_counts or
                declared.get('instructions_status') != instruction_statuses or
                declared.get('transcript_sha_equal') is not True):
            raise ValueError('block summary contradicts individual raw runs')
        if abs(aa_drift - 1.0) > AA_DRIFT_TOLERANCE:
            raise ValueError('AA drift sentinel exceeded in block %d: %.4f outside %.4f'
                             % (block, aa_drift, AA_DRIFT_TOLERANCE))
        ratio = (cpu[1]+cpu[2])/(cpu[0]+cpu[3])
        user_ratio = (user[1]+user[2])/(user[0]+user[3])
        system_ratio = (system[1]+system[2])/(system[0]+system[3])
        iratio = None
        if all(x == 'available' for x in instruction_statuses):
            iratio = (instruction_counts[1]+instruction_counts[2])/(instruction_counts[0]+instruction_counts[3])
            instruction_ratios.append(iratio)
            a_instructions += [instruction_counts[0], instruction_counts[3]]
            b_instructions += [instruction_counts[1], instruction_counts[2]]
        ratios.append(ratio); placebo.append(aa_drift)
        user_ratios.append(user_ratio); system_ratios.append(system_ratio)
        a_cpu += [cpu[0], cpu[3]]; b_cpu += [cpu[1], cpu[2]]
        a_user += [user[0], user[3]]; b_user += [user[1], user[2]]
        a_system += [system[0], system[3]]; b_system += [system[1], system[2]]
        paired.append({'block':block, 'worker_to_direct_cpu_ratio':ratio,
                       'worker_to_direct_user_cpu_ratio':user_ratio,
                       'worker_to_direct_system_cpu_ratio':system_ratio,
                       'worker_to_direct_instruction_ratio':iratio,
                       'AA_cpu_ratio':aa_drift, 'AA_adjacent_cpu_ratio':aa_adjacent,
                       'cpu_nanos':cpu, 'user_cpu_nanos':user, 'system_cpu_nanos':system,
                       'instructions_count':instruction_counts,
                       'instructions_status':instruction_statuses, 'wall_nanos':wall})

    unavailable_metrics = []
    layer_metrics = {}
    metric_statuses = {
        'instructions_count': ('instructions_status', 'available'),
        'vmhwm_kb': ('vmhwm_status', 'available'),
        'minor_page_faults': ('page_faults_status', 'available'),
        'major_page_faults': ('page_faults_status', 'available'),
        'java_heap_allocated_bytes': ('java_heap_status', 'available'),
        'java_gc_count': ('java_heap_status', 'available'),
    }
    for layer in ('A', 'B'):
        group = [r for r in raw if r['layer'] == layer]
        layer_metrics[layer] = {}
        for metric, (status_key, good_status) in metric_statuses.items():
            values = [r[metric] for r in group if r.get(status_key) == good_status and r.get(metric) is not None]
            if len(values) == len(group) and values:
                layer_metrics[layer][metric] = {'status':'available', 'summary':metric_summary(values)}
            else:
                status = 'unavailable' if not values else 'partial_unavailable'
                layer_metrics[layer][metric] = {'status':status, 'n_available':len(values), 'n_total':len(group),
                                                'summary':metric_summary(values) if values else None,
                                                'conclusion':'refused: metric unavailable for one or more runs'}
                if metric not in unavailable_metrics:
                    unavailable_metrics.append(metric)
    instruction_complete = len(instruction_ratios) == len(blocks)
    instruction_ratio_median = statistics.median(instruction_ratios) if instruction_complete else None
    instruction_ci = interval(instruction_ratios) if instruction_complete and len(instruction_ratios) >= 3 else None
    cpu_ratio_median = statistics.median(ratios)
    cpu_ci = interval(ratios)
    user_cpu_ratio_median = statistics.median(user_ratios)
    user_cpu_ci = interval(user_ratios)
    system_cpu_ratio_median = statistics.median(system_ratios)
    system_cpu_ci = interval(system_ratios)
    # Instruction counters are user-only, so the like-for-like comparison is
    # against user CPU time, not the user+system total.
    user_ratio_difference_pct = (100.0 * (instruction_ratio_median - user_cpu_ratio_median) / user_cpu_ratio_median
                                 if instruction_complete else None)
    if not instruction_complete:
        unavailable_metrics.append('worker/direct instruction ratio')

    r = cache[0]['run']['result']
    result = {
        'status':'COMPLETE_MEASURED', 'source_ref':header['rev_resolved'],
        'uid':header.get('uid'), 'perf_event_paranoid':header.get('perf_event_paranoid'),
        'instruction_backend':backend, 'perf_cpu':header.get('perf_cpu'),
        'supervisor_selinux_contexts':sorted({launch['root_supervisor'].get('selinux_context')
                                              for launch in launch_records if launch.get('root_supervisor')}),
        'workload_sha256':header['workload_sha256'], 'workload_bytes_each_run':header['workload_bytes'],
        'jit':header['jit'], 'runs':len(raw), 'blocks':len(blocks),
        'comparison':'current direct parser vs current worker pipeline, NOT an optimization speedup',
        'direct_cpu_ms_median_ABBA':statistics.median(a_cpu)/1e6,
        'worker_cpu_ms_median_ABBA':statistics.median(b_cpu)/1e6,
        'direct_user_cpu_ms_median_ABBA':statistics.median(a_user)/1e6,
        'worker_user_cpu_ms_median_ABBA':statistics.median(b_user)/1e6,
        'direct_system_cpu_ms_median_ABBA':statistics.median(a_system)/1e6,
        'worker_system_cpu_ms_median_ABBA':statistics.median(b_system)/1e6,
        'direct_MB_per_cpu_second_median_ABBA':statistics.median(header['workload_bytes']*1e3/x for x in a_cpu),
        'worker_MB_per_cpu_second_median_ABBA':statistics.median(header['workload_bytes']*1e3/x for x in b_cpu),
        'worker_to_direct_cpu_ratio_median':cpu_ratio_median,
        'worker_to_direct_cpu_ratio_bootstrap_ci95':cpu_ci,
        'worker_to_direct_user_cpu_ratio_median':user_cpu_ratio_median,
        'worker_to_direct_user_cpu_ratio_bootstrap_ci95':user_cpu_ci,
        'worker_to_direct_system_cpu_ratio_median':system_cpu_ratio_median,
        'worker_to_direct_system_cpu_ratio_bootstrap_ci95':system_cpu_ci,
        'worker_to_direct_instruction_ratio_median':instruction_ratio_median,
        'worker_to_direct_instruction_ratio_bootstrap_ci95':instruction_ci,
        'instruction_user_cpu_ratio_difference_pct':user_ratio_difference_pct,
        'instruction_conclusion':('available' if instruction_complete else
                                  'unavailable; no instruction ratio conclusion'),
        'per_layer_metrics':layer_metrics,
        'unavailable_metrics':sorted(set(unavailable_metrics)),
        'AA_drift_cpu_ratio_median':statistics.median(placebo),
        'AA_drift_cpu_ratio_bootstrap_ci95':interval(placebo),
        'AA_drift_cpu_ratio_tolerance':AA_DRIFT_TOLERANCE,
        'AA_adjacent_cpu_ratio_median':statistics.median([p['AA_adjacent_cpu_ratio'] for p in paired]),
        'paired_blocks':paired,
        'final_transcript_sha256':raw[0]['transcript_sha256'],
        'worker_append_commands':[x['append_commands'] for x in raw if x['layer']=='B'],
        'worker_snapshot_ms_wall':[x['metrics_snapshot_nanos_wall']/1e6 for x in raw if x['layer']=='B'],
        'cache':{'scenarios':r['scenarios'], 'total_reused_rows':r['total_reused_rows'],
                 'total_new_rows':r['total_new_rows'], 'immutability_mismatches':r['immutability_mismatches'],
                 'metrics':{key:r.get(key) for key in metric_statuses}},
        'limits':['bare ART with JIT disabled; not installed beta ART/AOT identity',
                  'A: 4KiB append calls; B: production 64KiB queue/32KiB batch/64KiB receive',
                  'B timing includes producer/consumer/GC and bounded stop/join, not only parser',
                  'four sequential ABBA blocks when default parent batch is used; CI remains sample-limited',
                  'AA drift sentinel compares the first and last A run of each block and rejects beyond +/-3%',
                  'CPU is split into getrusage user/system time; instruction counters are user-only, so compare instructions with user CPU, not the user+system total',
                  'cache timings are single-pass wall values; only row identity/copy counts are deterministic',
                  ('direct user-only perf_event_open counters summed over /proc/self/task threads present at interval start; later-created threads are not included'
                   if backend != 'root-supervisor' else
                   'root-only supervisor opens user-only counters for the app UID ART threads; CPU affinity is pinned and locked, zero counts and observed drift are rejected'),
                  'root-supervised UID drops do not restore the installed app SELinux domain; this is a controlled measurement environment, not production identity equivalence',
                  'VmHWM is process-level; clear_refs reset is best effort, so when reset fails the value includes pre-interval high-water memory',
                  'ART heap allocation/GC counters are VMDebug runtime stats and depend on ART configuration',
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
    corrupt = copy.deepcopy(entries); next(x for x in corrupt if x.get('kind')=='bench')['run']['result'].pop('instructions_count')
    cases['missing_instruction_metric']=corrupt
    corrupt = copy.deepcopy(entries); first=next(x for x in corrupt if x.get('kind')=='bench')['run']['result']
    first['instructions_status']='unavailable'
    first['instructions_count']=1
    cases['unavailable_instruction_with_forged_count']=corrupt
    corrupt = copy.deepcopy(entries); next(x for x in corrupt if x.get('kind')=='bench')['run']['result'].pop('java_gc_count')
    cases['missing_gc_metric']=corrupt
    corrupt = copy.deepcopy(entries); next(x for x in corrupt if x.get('kind')=='bench')['run']['perf_event_paranoid']+=1
    cases['paranoid_envelope_mismatch']=corrupt
    corrupt = copy.deepcopy(entries); next(x for x in corrupt if x.get('kind')=='bench')['run']['result'].pop('process_user_cpu_nanos')
    cases['missing_cpu_split']=corrupt
    corrupt = copy.deepcopy(entries)
    benches = [x for x in corrupt if x.get('kind') == 'bench']
    last = benches[5]['run']['result']
    for key in ('process_cpu_nanos', 'process_user_cpu_nanos', 'process_system_cpu_nanos'):
        last[key] = int(last[key] * 1.05)
    block = next(x for x in corrupt if x.get('kind') == 'meta')['blocks'][0]
    block['cpu_nanos'][5] = last['process_cpu_nanos']
    block['aa_drift_cpu_ratio'] = block['cpu_nanos'][5] / block['cpu_nanos'][0]
    block['aa_adjacent_cpu_ratio'] = block['cpu_nanos'][5] / block['cpu_nanos'][4]
    cases['false_aa_drift'] = corrupt
    for name, value in cases.items():
        try:
            verify(value, check_files=False, artifact_root=artifact_root)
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
