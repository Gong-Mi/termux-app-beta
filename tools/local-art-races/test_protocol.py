#!/usr/bin/env python3
"""Synthetic runner transcripts test rejection gates; they are not ART evidence."""
import copy
import importlib.util
from pathlib import Path
import unittest

spec=importlib.util.spec_from_file_location('race_runner',Path(__file__).with_name('run.py'))
r=importlib.util.module_from_spec(spec)
spec.loader.exec_module(r)


class Protocol(unittest.TestCase):
    def good(self):
        return r.parse('RUNTIME vm.name=Dalvik vm.version=2.1.0 uid=10717\n'
                       'CASE one\nRESULT one PASS\nSUMMARY total=1 pass=1 fail=0\n')

    def test_positive(self):
        self.assertTrue(r.semantic_outcome(self.good(),0,['one']))

    def test_missing_summary_or_runtime(self):
        for field in ('summary','runtime'):
            p=self.good();p[field]=None
            self.assertFalse(r.semantic_outcome(p,0,['one']))

    def test_missing_extra_and_duplicate_case(self):
        p=self.good()
        self.assertFalse(r.semantic_outcome(p,0,['one','two']))
        p['results']*=2;p['cases']*=2
        self.assertFalse(r.semantic_outcome(p,0,['one']))

    def test_signal_and_wrong_summary_rejected(self):
        self.assertFalse(r.semantic_outcome(self.good(),-6,['one']))
        p=self.good();p['summary']='SUMMARY total=1 pass=0 fail=1'
        self.assertFalse(r.semantic_outcome(p,0,['one']))

    def test_semantic_fail_is_complete_but_not_pass(self):
        p=self.good();p['results'][0]['verdict']='FAIL';p['summary']='SUMMARY total=1 pass=0 fail=1'
        self.assertTrue(r.semantic_outcome(p,1,['one']))
        self.assertFalse(r.semantic_outcome(p,0,['one']))

    def test_result_without_case_entry_rejected(self):
        p=self.good();p['cases']=[]
        self.assertFalse(r.semantic_outcome(p,0,['one']))


if __name__=='__main__':unittest.main(verbosity=2)
