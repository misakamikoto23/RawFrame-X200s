from pathlib import Path
import csv,sys,zipfile,json,hashlib
base=Path(__file__).resolve().parent
out=base.parent/'outputs';src=base/'log'
sys.path.insert(0,str(src))
from verify_log import rows
def load(p):return json.loads(p.read_text(encoding='utf8'))
names=['log-surface.json','log-p010.json','log-rawplus.json','log-long.json']
records=[row for n in names for row in rows(base/n)]
assert len(records)>=20
with (out/'X200s-Log-帧率核验.csv').open('w',encoding='utf-8-sig',newline='') as f:
    w=csv.DictWriter(f,fieldnames=records[0]);w.writeheader();w.writerows(records)
for row in records:
    if row['version']=='1.5.3':print(row)
with zipfile.ZipFile(out/'X200s-Log-1.5.3-source.zip','w',zipfile.ZIP_DEFLATED) as z:
    for file in sorted(src.rglob('*')):
        if file.is_file() and file.suffix in ('.java','.md','.py','.xml'):z.write(file,'probe/'+file.relative_to(src).as_posix())
    z.write(base/'check_log_ramp.py','probe/check_log_ramp.py')
with zipfile.ZipFile(out/'X200s-Log-实测数据.zip','w',zipfile.ZIP_DEFLATED) as z:
    for n in names+['surface-ramp.json','surface-ramp.hevc','log-ramp.hevc','log-ramp.json','check_log_ramp.py']:
        z.write(base/n,n)
    z.write(src/'verify_log.py','verify_log.py')
    z.write(out/'X200s-Log-帧率核验.csv','timing.csv')
    z.writestr('说明.txt','log-surface 为首轮 8 位 EGL 中间画面对照。log-p010 为第二轮 P010 数值直通、RAW 及 HLG 中间码流。log-rawplus 为七种 RAW 会话配置，log-long 为各 15 秒复测。surface-ramp、log-ramp 为程序生成的灰阶单帧和数值对比，未保存实拍视频。verify_log.py 可传多个报告名，生成 CSV 到标准输出。')
for name in ('X200s-Log-实测数据.zip','X200s-Log-1.5.3-source.zip'):
    with zipfile.ZipFile(out/name) as z:assert z.testzip()==None;print(name,len(z.namelist()))
assert hashlib.sha256((out/'X200s-Log-1.5.3.apk').read_bytes()).hexdigest()=='63c40e19a8edb4ac196528c5d813841717011aafeedfa40995ed660762a7f089'
