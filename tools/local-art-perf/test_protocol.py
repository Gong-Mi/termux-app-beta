#!/usr/bin/env python3
"""Synthetic output fixtures test gate strictness, not ART behavior."""
import copy
import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest

spec = importlib.util.spec_from_file_location('local_perf_runner', Path(__file__).with_name('run.py'))
runner = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runner)


class Gates(unittest.TestCase):
    def metrics(self):
        return {'uid': 10123, 'perf_event_paranoid': -1,
                'instructions_status': 'available', 'instructions_count': 123456,
                'instructions_open_errno': 0, 'instructions_read_errno': 0,
                'instructions_thread_count': 3,
                'instructions_backend': 'direct',
                'instructions_affinity_checks': 0, 'instructions_affinity_failures': 0,
                'cpu_split_status': 'available', 'process_user_cpu_nanos': 1000,
                'process_system_cpu_nanos': 234,
                'page_faults_status': 'available', 'minor_page_faults': 2, 'major_page_faults': 0,
                'vmhwm_status': 'available', 'vmhwm_kb': 5000, 'vmhwm_start_kb': 4800, 'vmhwm_reset': True,
                'java_heap_status': 'available', 'java_heap_allocated_bytes': 4096, 'java_gc_count': 0,
                'java_heap_error': ''}

    def bench(self):
        result = {'layer': 'B', 'workload_sha256': 'a' * 64, 'workload_bytes': 1024,
                  'process_cpu_nanos': 1234, 'wall_nanos': 5000,
                  'cpu_source': 'jni:clock_gettime(CLOCK_PROCESS_CPUTIME_ID)',
                  'metrics_input_bytes': 1024, 'published_frames': 2,
                  'frames_consumed': 2, 'transcript_sha256': 'b' * 64,
                  'art_runtime': 'Dalvik 2.1.0'}
        result.update(self.metrics())
        return {'rc': 0, 'result_count': 1, 'stdout_raw': '', 'uid': 10123,
                'perf_event_paranoid': -1, 'result': result}

    def cache(self):
        expected = [('baseline-full-copy',24), ('idle-nochange',0), ('sparse-single-row',1),
                    ('full-fill',24), ('scroll-rotate',24), ('viewport-pan-up',1),
                    ('viewport-pan-back',1), ('block-copy-3-rows',3), ('resize-full-dirty',24)]
        scenarios = [{'name': name, 'new_rows': new, 'reused_rows': 24-new,
                      'expected_new_rows': new, 'expect_ok': True,
                      'content_matches_fresh_copy': True,
                      'snapshot_stable_after_later_mutations': True} for name,new in expected]
        result = {'kind':'cache_check','rows':24,'scenarios':scenarios,
                  'all_content_matches_fresh_copy':True,'all_expectations_ok':True,
                  'immutability_mismatches':0,'total_new_rows':102,'total_reused_rows':114,
                  'art_runtime':'Dalvik 2.1.0'}
        result.update(self.metrics())
        return {'rc':0, 'result_count':1, 'stdout_raw':'', 'uid':10123,
                'perf_event_paranoid':-1, 'result':result}

    def check_bench(self, rec):
        return runner.validate_bench(rec, 'B', SimpleNamespace(workload_bytes=1024), 'a'*64)

    def test_bench_positive(self):
        self.check_bench(self.bench())

    def test_bench_receipt_survives_silenced_stdout(self):
        rec=self.bench()
        rec['stdout_raw']=''
        rec['stdout']=[]
        self.check_bench(rec)

    def test_bench_rejects_consumed_failures(self):
        variants = [('rc', -6), ('result_count', 0), ('result_count', 2)]
        for key,value in variants:
            with self.subTest(key=key,value=value):
                rec=self.bench(); rec[key]=value
                with self.assertRaises(ValueError): self.check_bench(rec)
        for key,value in [('layer','A'),('workload_bytes',1023),('workload_sha256','c'*64),
                          ('metrics_input_bytes',1000),('process_cpu_nanos',0),('wall_nanos',0),
                          ('cpu_source','uninitialized'),('frames_consumed',0),('published_frames',0),
                          ('transcript_sha256','')]:
            with self.subTest(key=key):
                rec=self.bench(); rec['result'][key]=value
                with self.assertRaises(ValueError): self.check_bench(rec)

    def test_metrics_missing_or_inconsistent_are_rejected(self):
        for field in ('instructions_count', 'perf_event_paranoid', 'vmhwm_kb', 'minor_page_faults',
                      'java_heap_allocated_bytes', 'java_gc_count', 'cpu_split_status',
                      'process_user_cpu_nanos', 'process_system_cpu_nanos'):
            with self.subTest(field=field):
                rec=self.bench(); rec['result'].pop(field)
                with self.assertRaises(ValueError): self.check_bench(rec)
        variants = [
            ('instructions_count', None),
            ('instructions_thread_count', 0),
            ('vmhwm_kb', 1),
            ('minor_page_faults', -1),
            ('java_gc_count', -1),
            ('process_user_cpu_nanos', -1),
            ('process_system_cpu_nanos', 10**9),
            ('cpu_split_status', 'unknown'),
        ]
        for key,value in variants:
            with self.subTest(key=key):
                rec=self.bench(); rec['result'][key]=value
                with self.assertRaises(ValueError): self.check_bench(rec)
        rec=self.bench(); rec['perf_event_paranoid']=-2
        with self.assertRaises(ValueError): self.check_bench(rec)

    def test_formal_bench_requires_available_cpu_split(self):
        rec=self.bench()
        rec['result'].update({'cpu_split_status':'unavailable',
                              'process_user_cpu_nanos':None,
                              'process_system_cpu_nanos':None})
        with self.assertRaises(ValueError): self.check_bench(rec)

    def test_explicitly_unavailable_instructions_are_not_used_as_counts(self):
        rec=self.bench()
        rec['result'].update({'instructions_status':'unavailable', 'instructions_count':None,
                              'instructions_open_errno':13, 'instructions_read_errno':0,
                              'instructions_thread_count':2})
        self.check_bench(rec)

    def test_unavailable_instruction_with_forged_count_is_rejected(self):
        rec=self.bench()
        rec['result']['instructions_status']='unavailable'
        rec['result']['instructions_open_errno']=13
        with self.assertRaises(ValueError): self.check_bench(rec)

    def test_root_supervisor_positive(self):
        rec = self.bench()
        rec['result'].update({'instructions_backend': 'root-supervisor',
                              'instructions_affinity_checks': 4})
        rec['root_supervisor'] = {'child_uid': 10123, 'child_gid': 10123,
                                  'no_new_privs': 1, 'cap_eff': 0, 'cpu': 0,
                                  'affinity_locked': True}
        self.check_bench(rec)

    def test_root_supervisor_rejects_uid_mismatch(self):
        rec = self.bench()
        rec['result'].update({'instructions_backend': 'root-supervisor',
                              'instructions_affinity_checks': 4})
        rec['root_supervisor'] = {'child_uid': 10124, 'child_gid': 10123,
                                  'no_new_privs': 1, 'cap_eff': 0, 'cpu': 0,
                                  'affinity_locked': True}
        with self.assertRaises(ValueError):
            self.check_bench(rec)

    def test_root_supervisor_rejects_affinity_drift(self):
        rec = self.bench()
        rec['result'].update({'instructions_backend': 'root-supervisor',
                              'instructions_affinity_checks': 4,
                              'instructions_affinity_failures': 1})
        rec['root_supervisor'] = {'child_uid': 10123, 'child_gid': 10123,
                                  'no_new_privs': 1, 'cap_eff': 0, 'cpu': 0,
                                  'affinity_locked': True}
        with self.assertRaises(ValueError):
            self.check_bench(rec)

    def test_cache_positive(self):
        runner.validate_cache(self.cache())

    def test_cache_rejects_false_green(self):
        for key,value in [('all_content_matches_fresh_copy',False),('all_expectations_ok',False),
                          ('immutability_mismatches',1),('total_new_rows',101),('total_reused_rows',113)]:
            with self.subTest(key=key):
                rec=self.cache(); rec['result'][key]=value
                with self.assertRaises(ValueError): runner.validate_cache(rec)
        for key,value in [('new_rows',5),('expected_new_rows',5),('expect_ok',False),
                          ('content_matches_fresh_copy',False),('snapshot_stable_after_later_mutations',False)]:
            with self.subTest(key=key):
                rec=self.cache(); rec['result']['scenarios'][1][key]=value
                with self.assertRaises(ValueError): runner.validate_cache(rec)
        for alter in ('missing','duplicate','unknown'):
            with self.subTest(alter=alter):
                rec=self.cache(); ss=rec['result']['scenarios']
                if alter=='missing': ss.pop()
                elif alter=='duplicate': ss.append(copy.deepcopy(ss[0]))
                else: ss[0]['name']='unknown'
                with self.assertRaises(ValueError): runner.validate_cache(rec)


if __name__ == '__main__':
    unittest.main(verbosity=2)
