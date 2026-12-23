from pathlib import Path
import subprocess as sp,shutil,json,sys,cv2 as cv,numpy as np
base=Path(__file__).resolve().parent
out=base.parent/'outputs'
p=base/'Take_20261221_014806_542'
shutil.copyfile(p/'fusion.mp4',out/'X200s-Duet-1.1.2-EV4-4K.mp4')
def panel(n,fr,xywh,label):
 x,y,w,h=xywh
 return (f"[{n}:v]select='eq(n,{fr})',crop={w}:{h}:{x}:{y},scale=480:264:flags=lanczos,setsar=1,setpts=PTS-STARTPTS,"
         "pad=492:332:6:62:color=0x12171b,"
         f"drawtext=fontfile='C\\:/Windows/Fonts/msyhbd.ttc':text='{label}':x=18:y=17:fontsize=23:fontcolor=0xf4f8fa[v{n}]")
def export(folder,fr1,fr2,rect1,rect2,ev,title):
 filt=';'.join([panel(0,fr1,rect1,'主摄    0 EV'),panel(1,fr2,rect2,'超广角    '+ev),panel(2,fr1,rect1,'机内融合    4K SDR'),'[v0][v1][v2]hstack=inputs=3[v]'])
 sp.run(['ffmpeg','-nostdin','-loglevel','error','-y','-i','main.mp4','-i','ultra.mp4','-i','fusion.mp4','-filter_complex',filt,'-map','[v]','-frames:v','1',str(out/title)],cwd=folder,check=True)
def yframe(name,n,rect):
 x,y,w,h=rect
 r=sp.check_output(['ffmpeg','-nostdin','-v','error','-i',str(p/(name+'.mp4')),'-vf',f"select='eq(n,{n})',crop={w}:{h}:{x}:{y},extractplanes=y",'-frames:v','1','-f','rawvideo','-pix_fmt','gray','pipe:1'])
 return np.frombuffer(r,np.uint8).reshape((h,w))
if __name__=='__main__':
 roi=(2080,352,480,264)
 export(p,26,25,roi,(2046,630,300,164),'−4 EV','X200s-4EV-灯罩对照.png')
 a=yframe('main',26,roi);f=yframe('fusion',26,roi)
 ns,m,stats,c=cv.connectedComponentsWithStats((a>=234).astype('uint8'))
 region=cv.erode((m==(np.argmax(stats[1:,4])+1)).astype('uint8'),cv.getStructuringElement(cv.MORPH_ELLIPSE,(31,31)))>0
 print('n',region.sum(),'fraction below 230',float((f[region]<230).mean()))
 for label,y in [('main',a),('fusion',f)]:
  print(label,'avg,std,quantiles',y[region].mean(),y[region].std(),np.percentile(y[region],[1,5,50,95,99]))
