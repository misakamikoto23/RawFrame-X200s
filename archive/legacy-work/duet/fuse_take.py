"""X200s experiment. 4K main-lens luma detail + registered wide-lens exposure fusion.

Run: python fuse_take.py Take_folder out.mp4
Requires Python 3.10+, NumPy, opencv-python, and ffmpeg. Uses a local HEVC
NVENC encoder by default. Set DUET_CPU=1 for libx265. Input is video-range
Rec.709 YUV420p. Output is a Rec.709 tone-mapped visualization, not scene RAW.
Designed for the first X200s take whose two tracks have identical source PTS.
"""
import cv2 as cv, numpy as np, json, os, subprocess as sp, csv, sys, time
from pathlib import Path

cv.setNumThreads(5)
W,H=960,540
X,Y=np.meshgrid(np.arange(W,dtype=np.float32),np.arange(H,dtype=np.float32))
LOW=(W,H)
SIFT=cv.SIFT_create(nfeatures=1050,contrastThreshold=.027)
FLOW=cv.DISOpticalFlow_create(cv.DISOPTICAL_FLOW_PRESET_FAST)
FLOW.setFinestScale(1)
FLOW.setVariationalRefinementIterations(3)
CLAHE=cv.createCLAHE(1.7,(10,6))
def clip(x):return np.clip(x,0,1)
def blur(x,s):return cv.GaussianBlur(x,(0,0),s)
def mean(x,k):return cv.boxFilter(x,-1,(k,k))
def gray8(v):return np.uint8(np.clip(v*255+.5,0,255))
def smooth(x):
    x=clip(x)
    return x*x*(3-2*x)
def remap(img,m):
    return cv.remap(img,m,None,cv.INTER_LINEAR,borderMode=cv.BORDER_REPLICATE)

class Stereo:
    def __init__(self):
        self.prev=None
    def align(self,a,b):
        # Nominal pinhole scaling from this device's focal length and active sensor size.
        bw,bh=b.shape[1],b.shape[0]
        ratio=(2.32/5.222)/(5.6/8.192)
        prior=np.float32([[ratio*bw/W,0,(1-ratio)*bw/2],[0,ratio*bh/H,(1-ratio)*bh/2],[0,0,1]])
        raw=cv.warpPerspective(b,prior,LOW,flags=cv.INTER_LINEAR|cv.WARP_INVERSE_MAP)
        points=[]
        m=CLAHE.apply(a)
        u=CLAHE.apply(raw)
        p,d=SIFT.detectAndCompute(m,None)
        q,e=SIFT.detectAndCompute(u,None)
        if d is not None and e is not None and len(e)>2:
            points=[(p[r.queryIdx].pt,q[r.trainIdx].pt) for r,t in cv.BFMatcher().knnMatch(d,e,k=2)
                    if r.distance<.74*t.distance]
        h=None;inliers=0
        if len(points)>=12:
            src,dst=np.float32(points).transpose(1,0,2).copy()
            h,mask=cv.estimateAffinePartial2D(src,dst,method=cv.RANSAC,ransacReprojThreshold=4,maxIters=2000)
            if h is not None:
                inliers=int(mask.sum())
                if inliers<10 or not (.86<h[0,0]<1.13) or abs(h[1,0])>.12 or max(abs(h[:,2]))>115:h=None
        if h is None:
            h=self.prev if self.prev is not None else np.float32([[1,0,0],[0,1,0]])
        self.prev=h
        transform=prior@np.vstack((h,[0.,0.,1.]))
        base=cv.warpPerspective(b,transform,LOW,flags=cv.INTER_LINEAR|cv.WARP_INVERSE_MAP)
        v=CLAHE.apply(base)
        f=FLOW.calc(m,v,None)
        g=FLOW.calc(v,m,None)
        loc=np.dstack((X,Y))+f
        err=f+remap(g,loc)
        fb=cv.magnitude(err[:,:,0],err[:,:,1])
        aligned=remap(base,loc)
        inside=(loc[:,:,0]>1)&(loc[:,:,0]<W-2)&(loc[:,:,1]>1)&(loc[:,:,1]<H-2)
        return aligned,np.exp(-.36*fb*fb)*inside, inliers, float(np.median(fb))

    def fuse(self,y,wide):
        a=cv.resize(y,LOW,interpolation=cv.INTER_AREA)
        u,geom,n,fb=self.align(a,wide)
        m=clip((a.astype(np.float32)-16)/219)
        w=clip((u.astype(np.float32)-16)/219)
        # Suppress mismatched edges, clipping, disocclusions and motion blur.
        d=m-w
        err=abs(d-mean(d,13))
        confidence=geom*np.exp(-55*mean(err*err,5)-7*d*d)
        confidence*=smooth((w-.01)/.11)*smooth((1-w)/.09)
        confidence*=smooth((1-m)/.035)
        confidence=blur(confidence,1.25)
        # Smooth radiometric compensation, retaining complementary gradients.
        bias=mean(mean(d,43),39)
        donor=clip(w+np.clip(.76*bias,-.12,.12))
        em=np.exp(-((m-.52)**2)/.13)
        ew=np.exp(-((w-.52)**2)/.13)
        wt=confidence*clip((.72*ew)/(.9*em+.8*ew+.04))*.9
        # Blend matched low and medium spatial bands. Keep the primary sensor's
        # finest edges and all chroma so changing WB cannot create color fringes.
        diff=donor-m
        low=mean(mean(diff,15),13)
        corr=(blur(diff,.85)-low)*wt+low*mean(wt,15)
        corr=np.clip(corr,-.058,.045)
        fused=clip(m+corr)
        # Compress broad highlights and raise shadow detail with a fixed,
        # temporally stable curve. Mask hard clipping to avoid fabricated detail.
        base=mean(mean(fused,19),17)
        lift=(.096*(1-base)**2-.039*base**2)*smooth(fused/.12)*smooth((1-fused)/.115)
        contrast=.10*(fused-base)
        delta=(corr+lift+contrast)*smooth((1-m)/.06)*smooth(m/.05)
        delta=np.maximum(np.minimum(delta,1-m),-m)
        # 16-bit signed correction avoids an extra 4K float conversion.
        plus=np.rint(cv.resize(delta*219,(3840,2160),interpolation=cv.INTER_LINEAR)).astype(np.int16)
        yout=cv.add(y,plus,dtype=cv.CV_8U)
        mainclip=m>=.999
        bothclip=mainclip&(w>=.99)
        return yout,[n,fb,float(wt.mean()),float((abs(corr)*219).mean()),int(mainclip.sum()),int(bothclip.sum())]

def input_stream(path,small):
    args=['ffmpeg','-v','error','-threads','4','-i',str(path),'-an','-fps_mode','passthrough']
    if small:args+=['-vf','scale=1536:864:flags=area,format=yuv420p,extractplanes=y','-pix_fmt','gray']
    else:args+=['-pix_fmt','yuv420p']
    return sp.Popen(args+['-f','rawvideo','pipe:1'],stdout=sp.PIPE,bufsize=16<<20)

def run(root,out):
    if out.suffix.lower()!='.mp4' or out.exists() or out.with_suffix('.csv').exists():
        raise ValueError("请使用新的 .mp4 文件名，MP4 和同名 CSV 都不能与现有文件重名。")
    meta=json.loads((root/'take.json').read_text('utf8'))
    data=[list(csv.DictReader((root/(f+'.csv')).open(encoding='utf-8-sig'))) for f in ('main','ultra')]
    assert len(data[0])==len(data[1]) and all(x['source_pts_us']==y['source_pts_us'] for x,y in zip(*data))
    for x,y in zip(*data):
        if x['frame_number'] or y['frame_number']:
            assert x['frame_number']==y['frame_number']
    pts=[int(f['mp4_pts_us']) for f in data[0]]
    slots=np.rint(np.array(pts)*.00003).astype(int)
    assert slots[0]==0 and min(np.diff(slots))>=1
    extra=''.join('+%d*gte(N\\,%d)'%(s-1,i+1) for i,s in enumerate(np.diff(slots)) if s>1)
    codec=['-c:v','hevc_nvenc','-preset','p5','-tune','hq','-rc','vbr','-cq','16','-b:v','36M','-maxrate','65M','-bufsize','85M']
    if os.getenv('DUET_CPU'):codec=['-c:v','libx265','-preset','fast','-crf','16']
    cmd=['ffmpeg','-v','error','-y','-f','rawvideo','-pix_fmt','yuv420p','-s','3840x2160','-r','30','-i','pipe:0',
         '-vf',f'setpts=N{extra}','-fps_mode','passthrough']+codec+['-tag:v','hvc1','-color_range','tv',
         '-colorspace','bt709','-color_trc','bt709','-color_primaries','bt709','-movflags','+faststart']
    if meta['rotation']:cmd+=['-metadata:s:v:0','rotate='+str(meta['rotation'])]
    assert meta['rotation']==0,'This version expects landscape with rotation=0'
    m=input_stream(root/'main.mp4',False)
    w=input_stream(root/'ultra.mp4',True)
    enc=sp.Popen(cmd+[str(out)],stdin=sp.PIPE,bufsize=16<<20)
    fusion=Stereo();start=time.monotonic()
    try:
        with out.with_suffix('.csv').open('w',newline='',encoding='utf8') as fp:
            log=csv.writer(fp)
            log.writerow(['frame','source_pts_us','has_exposure','ransac_inliers','motion_fb_median_px_960','mean_wide_weight','mean_abs_wide_delta_Y','main_clip_960','both_clip_960'])
            for i in range(len(pts)):
                primary=m.stdout.read(3840*2160*3//2)
                secondary=w.stdout.read(1536*864)
                assert len(primary)==3840*2160*3//2 and len(secondary)==1536*864
                y=np.frombuffer(primary,np.uint8,count=3840*2160).reshape(2160,3840)
                wide=np.frombuffer(secondary,np.uint8).reshape(864,1536)
                yy,stats=fusion.fuse(y,wide)
                enc.stdin.write(yy);enc.stdin.write(memoryview(primary)[3840*2160:])
                log.writerow([i,data[0][i]['source_pts_us'],int(bool(data[0][i]['exposure_ns']))]+stats)
                if i%40==0:
                    fp.flush()
                    print(i,round(time.monotonic()-start,1),stats,flush=True)
        enc.stdin.close()
        if enc.wait()!=0 or m.wait()!=0 or w.wait()!=0:raise RuntimeError("Transcode failed")
    finally:
        for p in [m,w,enc]:
            if p.poll() is None:p.terminate()
if __name__=='__main__':
    run(Path(sys.argv[1]),Path(sys.argv[2]))
