from pathlib import Path
import json,zipfile,re,csv,shutil,hashlib
base=Path(__file__).resolve().parent
out=base.parent/'outputs'
oem=base/'oem'
latest=base/'verify_1797788638192'
takes=[base/('Take_20261221_'+i) for i in ['013949_239','014415_341','014428_967','014806_542','014858_496']]
def get(file):return json.loads(file.read_text(encoding='utf8'))
filename=out/'X200s-Duet-1.1.2-evidence.zip'
with zipfile.ZipFile(filename,'w',zipfile.ZIP_DEFLATED) as z:
 for file in ['resolve.txt','manifest.txt','version.txt','oem.json','switch.json','short.json','ready.json','fusion_check.json']:
  z.write(oem/file,'camera/'+file)
 for name in ['chart_main.mp4','chart_ultra.mp4','chart_fusion.mp4','measure.json']:
  z.write(latest/name,'test/'+name)
 z.write(base/'lamp_samples.csv',takes[0].name+'/lamp_samples_v111.csv')
 z.write(base/'verify_1797788375532/measure.json','test/previous_4K30.json')
 z.write(oem/'v11/fusion_check.json','test/previous_4K30_check.json')
 for t in takes:
  rec=get(t/'take.json');res=get(t/'fusion.json')
  assert rec['usable'] and rec['metadata']['mainEvMatches']==rec['metadata']['ultraEvMatches']==res['frames']
  assert res['video']['valid'] and res['video']['frames']==res['frames']
  print(t.name,rec['ultraEv'],res['frames'],res['elapsedMs'],res['video']['nonIncreasingPts'])
  for file in t.iterdir():
   if file.suffix in ['.json','.csv']:z.write(file,t.name+'/'+file.name)
 z.writestr('说明.txt','camera 目录为 X200s 相机能力、控件切换自检及录像自检资料。test 是手机端产生的模拟图和数值校验。Take 为五条实拍的参数记录和检查数据，不含实拍视频。第一条灯芯采样使用 1.1.1 复算结果，其余采样均来自对应的机内成片。')
with zipfile.ZipFile(filename) as z:assert z.testzip()==None;print(filename.name,filename.stat().st_size,len(z.namelist()))
assert hashlib.sha256((out/'X200s-Duet-1.1.2.apk').read_bytes()).hexdigest()=='3d0538487b6cf6aee696e1d7a1cab09f3a1ace95d1d7fcae6ca90c65e9d53e33'
assert (out/'X200s-Duet-1.1.2-EV4-4K.mp4').read_bytes()==(takes[3]/'fusion.mp4').read_bytes()
for p in (out/'X200s-原厂相机与系统接口.md',out/'X200s-双摄机内融合实测.md'):
 for link in re.findall(r'\]\(([^()]+)\)',p.read_text(encoding='utf8')):
  if not link.startswith('http'):assert (out/link).is_file(),link
 print('OK',p.name)
