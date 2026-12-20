from pathlib import Path
import hashlib, json, zipfile, csv, sys
from dual_analysis import analyse
here=Path(__file__).parent
out=here.parent/'outputs'
version='1.3'
prefix='X200s-Dual-'+version
raw=json.loads((here/'dual.json').read_text(encoding='utf8'))
tests=[t for t in raw['trials'] if t.get('dual') and t.get('appVersion')==version]
batch=tests[-1]['batch']
ts=[t for t in tests if t['batch']==batch]
assert [t['index'] for t in ts]==list(range(1,ts[-1]['total']+1))
apk=out/(prefix+'.apk')
digest=hashlib.sha256(apk.read_bytes()).hexdigest()
assert digest==hashlib.sha256((here/'probe_build/X200s-Probe.apk').read_bytes()).hexdigest()
doc={k:raw[k] for k in ('version','firmware','dualCapabilities','updatedEpochMs')}
doc.update({'appVersion':version,'apkSHA256':digest,'camera':raw['camera'].copy(),'trials':ts})
doc['camera']['cameras']=[c for c in doc['camera']['cameras'] if c['id'] in ('0','2','4')]
doc['scope']='仅保留本轮双摄实测和相关相机信息。试验编号见 index 字段。'
results=out/(prefix+'.json')
results.write_text(json.dumps(doc,ensure_ascii=False,indent=1),encoding='utf8')
rows=[analyse(t) for t in ts]
csvfile=out/(prefix+'.csv')
with csvfile.open('w',newline='',encoding='utf-8-sig') as f:
    writer=csv.DictWriter(f,fieldnames=list(rows[0]))
    writer.writeheader()
    writer.writerows(rows)
src=here/'probe'
archive=out/(prefix+'-source.zip')
with zipfile.ZipFile(archive,'w',zipfile.ZIP_DEFLATED) as z:
    for f in sorted(src.rglob('*')):
        if f.is_file() and f.suffix in {'.md','.xml','.py','.java'}:
            z.write(f,'X200s-Dual/'+f.relative_to(src).as_posix())
    z.write(here/'dual_analysis.py','X200s-Dual/dual_analysis.py')
with zipfile.ZipFile(archive) as z:
    assert z.testzip() is None
    print(z.namelist())
with csvfile.open('r',newline='',encoding='utf-8-sig') as f:
    assert len(list(csv.DictReader(f)))==len(json.loads(results.read_text('utf-8'))['trials'])==len(ts)
print('APK',digest,'batch',batch,len(ts))
