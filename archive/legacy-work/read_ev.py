from pathlib import Path
import json,sys,subprocess,time
base=Path(__file__).parent
adb=base/'sdk/adb/platform-tools/adb.exe'
def read(*args):
 r=subprocess.run([str(adb),'-d',*args],stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=22)
 return r.stdout.decode('utf8','replace').strip()
if read('shell','getprop','ro.product.model')!='V2458A':raise RuntimeError("未连接 V2458A")
for _ in range(int(sys.argv[1])):
 t=read('exec-out','run-as','lab.x200s.probe','cat','files/exposure.json')
 if t.startswith('{') and t.endswith('}'):
  j=json.loads(t)
  if j.get("epochMs",0)>int(sys.argv[2] if len(sys.argv)>2 else 0):
   print(j.get('epochMs'),j['status'],j.get('summary',''),len(j.get('phases',[])))
   (base/'ev.json').write_text(t,encoding='utf8')
   (base/('ev-'+str(j.get('epochMs'))+'.json')).write_text(t,encoding='utf8')
   break
 if not read('shell','pidof','lab.x200s.probe'):
  print("应用已退出");break
 time.sleep(3)
else:
 print('暂未生成新结果',read('exec-out','run-as','lab.x200s.probe','cat','files/progress.json')[:250])
