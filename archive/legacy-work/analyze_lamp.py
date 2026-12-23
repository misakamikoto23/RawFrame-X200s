from pathlib import Path
import csv,json,subprocess as sp,sys,numpy as np,cv2 as cv
cv.setNumThreads(4)
base=Path(__file__).resolve().parent
p=base/sys.argv[1]
def times(name):
 rows=list(csv.DictReader((p/(name+'.csv')).open(encoding='utf8')))
 return np.array([int(r['source_pts_us'])+(int(r['exposure_ns'])+int(r['rolling_shutter_skew_ns']))//2000 for r in rows])
ta=times('main');tb=times('ultra')
match=np.abs(ta[:,None]-tb[None,:]).argmin(axis=1)
print('pairing lag',np.unique(match-np.arange(len(match)),return_counts=True))
W,H=960,540
def decode(name):
 path=p/(name+'.mp4') if not name.endswith('.mp4') else Path(name)
 meta=json.loads(sp.check_output(['ffprobe','-v','error','-of','json','-select_streams','v','-show_entries','stream=duration,nb_frames,width,height,color_range,color_space,color_transfer,pix_fmt:packet=pts_time',str(path)]))
 data=sp.check_output(['ffmpeg','-nostdin','-v','error','-xerror','-threads','4','-i',str(path),'-vf','extractplanes=y,scale=960:540:flags=area','-fps_mode','passthrough','-pix_fmt','gray','-f','rawvideo','pipe:1'])
 imgs=np.frombuffer(data,dtype=np.uint8).reshape(-1,H,W)
 pts=np.array([round(float(pkt['pts_time'])*1e6) for pkt in meta['packets']])
 assert len(pts)==len(imgs) and np.all(np.diff(pts)>0)
 print(path.name,meta['streams'][0],np.percentile(imgs,[1,50,90,95,98,99,99.5,99.95,100]),'Y>=234',round(float((imgs>=234).mean()*100),3))
 return imgs,pts
a,pts=decode('main');b,pu=decode('ultra');f,fp=decode(sys.argv[2] if len(sys.argv)>2 else 'fusion')
assert abs(pts-fp).max()<=2000
print('PTS',np.abs(pts-fp).max())
def spot(gray,isWide):
 # Find the largest bright lamp-like white component on each frame, then sample a small central disc.
 n,l,stats,centers=cv.connectedComponentsWithStats((gray>=232).astype('uint8'))
 good=[i for i in range(1,n) if stats[i,4]>(350 if isWide else 900) and centers[i][1]<H*.7]
 if not good:return None
 j=max(good,key=lambda i:stats[i,4])
 x,y=centers[j];r=min(stats[j,2:4])//5
 if y<r or r<3 or x<r:return None
 return int(round(x)),int(round(y)),int(r),stats[j,4]
records=[]
def sample(gray,roi):
 x,y,r,size=roi;im=gray[y-r:y+r+1,x-r:x+r+1];return float(np.mean(im)),float(np.std(im)),float((im>=234).mean())
for i in range(len(a)):
 j=match[i];u=spot(a[i],False);v=spot(b[j],True)
 if u is None or v is None: continue
 if np.linalg.norm((np.array(u[:2])-[480,270])*.65+[480,270]-np.array(v[:2]))>44:continue
 records.append([i,j,*u,*v,*sample(a[i],u),*sample(b[j],v),*sample(f[i],u)])
d=np.array(records).reshape(-1,19)
print('detected',len(d))
if not len(d):sys.exit()
for i in [0,15,30,45,60,75,85]:
 print(i,d[d[:,0]==i].round(3))
print('spot median',np.median(d[:,10:],axis=0),'min',np.min(d[:,10:],axis=0))
print('frames >99% pixels nearly white in both',np.sum((d[:,12]>.99)&(d[:,15]>.99)))
for lo,hi in [(16,150),(150,195),(195,220),(220,232),(232,255)]:
 mask=(a>=lo)&(a<hi);x=f[mask].astype('f')-a[mask]
 print(lo,hi,'n',len(x),'mean',x.mean(),'avg abs',abs(x).mean(),np.percentile(x,[5,50,95]))
for i in [min(len(f)-1,45)]:
 for name,img,roi in [('main',a[i],(425,410,640,516)),('fusion',f[i],(425,410,640,516)),('wide',b[match[i]],(461,360,557,398))]:
  x,y,X,Y=roi;z=img[y:Y,x:X];print(i,name,'region',z.mean(),z.std(),np.percentile(z,[1,5,50,95,99]))
out=p/'lamp_samples.csv'
np.savetxt(out,d,fmt='%.5f',delimiter=',',comments='',header='main_idx,wide_idx,main_x,main_y,main_radius,main_area,wide_x,wide_y,wide_radius,wide_area,main_y_mean,main_sd,main_white_fraction,wide_y_mean,wide_sd,wide_white_fraction,fused_y_mean,fused_sd,fused_white_fraction')
