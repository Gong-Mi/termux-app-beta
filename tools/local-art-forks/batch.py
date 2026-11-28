#!/usr/bin/env python3
"""Run each byte-identical production ByteQueue once; bind EVERY repo member.

This proves only the class contract, not the production multi-writer reachability
of every member App. Never use a duplicate-source grouping as a whole-App audit.
"""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys

HERE=Path(__file__).resolve().parent

def sha(p):return hashlib.sha256(Path(p).read_bytes()).hexdigest()

def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument('--groups',type=Path,required=True)
    ap.add_argument('--out',type=Path,required=True)
    a=ap.parse_args();out=a.out.resolve();out.mkdir(parents=True,exist_ok=False)
    groups=json.loads(a.groups.read_text())['ByteQueue.java']
    report={'schema':'cross-fork-queue-batch/1','status':'RUNNING','group_manifest_sha256':sha(a.groups),'groups':[],
            'scope':'exact source equivalence + real ART ByteQueue contracts; caller reachability NOT certified'}
    def save():(out/'result.json').write_text(json.dumps(report,indent=2)+'\n')
    save()
    try:
        roster=[]
        for digest,members in groups.items():
            if not members:raise RuntimeError('empty source group')
            for m in members:
                if sha(m['path'])!=digest:raise RuntimeError('source drift: '+m['repo'])
                roster.append(m['repo'])
            source=Path(members[0]['path']);folder=out/digest
            argv=[sys.executable,str(HERE/'run.py'),'--source',str(source),'--identity','source-sha256:'+digest,'--out',str(folder)]
            if source.read_text().count('mOpen = false;\n        notify();')==1:argv+=['--with-notifyall-control']
            p=subprocess.run(argv,capture_output=True,timeout=180)
            (out/(digest+'.stdout')).write_bytes(p.stdout);(out/(digest+'.stderr')).write_bytes(p.stderr)
            result=json.loads((folder/'result.json').read_text())
            valid=p.returncode==0 and result['source_sha256']==digest and result['source_unchanged'] and all(r['valid'] for r in result['runs'])
            rec={'source_sha256':digest,'members':members,'argv':argv,'rc':p.returncode,'accepted':valid,'result':str(folder/'result.json'),
                 'baseline_results':result['runs'][0]['results'],'mechanism_control_valid':result.get('mechanism_control_valid')}
            report['groups'].append(rec);save()
            if not valid:raise RuntimeError('group evidence incomplete: '+digest)
            print(digest[:16],len(members),'repos',rec['baseline_results'],flush=True)
        if len(set(roster))!=len(roster):raise RuntimeError('repository appears in multiple ByteQueue groups')
        report.update(status='COMPLETE_CONTRACT_RESULTS',source_groups=len(groups),repository_members=len(roster),repository_roster=sorted(roster))
        save();print('REPORT',out/'result.json')
    except Exception as e:
        report.update(status='FAILED',error=repr(e));save();raise

if __name__=='__main__':main()
