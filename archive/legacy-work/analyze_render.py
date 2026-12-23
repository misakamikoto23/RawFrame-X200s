from pathlib import Path
import numpy as np,json,subprocess as sp, shutil
base=Path(__file__).resolve().parent
out=base.parent/'outputs'
folder=base/json.loads((base/'oem/fusion_check.json').read_text(encoding='utf8'))['folder']
def decode(path):
    meta=json.loads(sp.check_output(['ffprobe','-v','error','-of','json','-select_streams','v','-show_entries','stream=avg_frame_rate,color_range,color_space,color_transfer,color_primaries,codec_name,pix_fmt,width,height,duration:packet=pts_time',str(path)]))
    raw=sp.check_output(['ffmpeg','-nostdin','-xerror','-v','error','-threads','5','-i',str(path),'-vf','scale=768:432:flags=area,format=gray','-fps_mode','passthrough','-pix_fmt','gray','-f','rawvideo','pipe:1'])
    frames=np.frombuffer(raw,dtype=np.uint8).reshape(-1,432,768)
    pts=np.array([round(float(p['pts_time'])*1e6) for p in meta['packets']])
    assert len(pts)==len(frames) and np.all(np.diff(pts)>0)
    return frames,pts,meta['streams'][0]
r={'testRegion':'11 bar centers on normalized main x=0.65,0.67,...,0.85 and y=0.46..0.54, mapped to wide using scale 0.65. Grayscale 0..255.','chart':{}}
for source in ['main','ultra','fusion']:
    f,t,m=decode(folder/f'chart_{source}.mp4')
    uv=np.arange(.65,.86,.02)
    if source=='ultra':uv=.5+(uv-.5)*.65
    readings=np.array([f[:,199:233,int(x*768)-2:int(x*768)+2].mean(axis=(1,2)) for x in uv]).T
    d=np.diff(readings,axis=1)
    r['chart'][source]={'barsMean':list(np.round(readings.mean(axis=0),2)),'minAdjacentContrast':float(np.min(abs(d))),'framesWithTenAlternatingStepsGt3':int(((d[:,::2]<-3).all(axis=1)&(d[:,1::2]>3).all(axis=1)).sum()),'meta':m}
before,t,_=decode(base/'Take_20261221_013949_239/main.mp4')
after,u,meta=decode(folder/'clip_fusion.mp4')
assert len(before)==len(after)==92 and abs(t-u).max()<=2000
diff=np.abs(after.astype(np.int16)-before)
r['clip']={'meta':meta,'frames':len(after),'maxContainerDeltaUs':int(abs(t-u).max()),'MAE':float(diff.mean()),'upsideDownMAE':float(np.abs(after.astype(np.int16)-before[:,::-1]).mean()),'maxFrameMAE':float(diff.mean(axis=(1,2)).max()),'sampledMeanShift':float(after.mean()-before.mean())}
assert r['clip']['MAE']<6 and r['clip']['upsideDownMAE']>r['clip']['MAE']*4
assert r['chart']['fusion']['framesWithTenAlternatingStepsGt3']==24 and r['chart']['main']['framesWithTenAlternatingStepsGt3']==0
print(json.dumps(r,ensure_ascii=False))
(folder/'measure.json').write_text(json.dumps(r,indent=2,ensure_ascii=False),encoding='utf8')
shutil.copyfile(folder/'clip_fusion.mp4',out/'X200s-Duet-1.1.1-4K15.mp4')
