import cv2 as c,numpy as np,subprocess,sys
M,W=[c.VideoCapture('outputs/Take_20261221_011324_073/'+s+'.mp4') for s in ['main','ultra']]
for V in [M,W]: V.set(c.CAP_PROP_ORIENTATION_AUTO,0)
P=subprocess.Popen(['work/sdk/jdk/jdk-17.0.21.1+2/bin/java.exe','-XX:-UsePerfData','-cp','work/align_qa','lab.x200s.duet.Run'],stdin=subprocess.PIPE,stdout=subprocess.PIPE)
def test(a,xy=None):
 rgba=np.zeros((216,384,4),np.uint8)
 for i,z in enumerate(a):
  rgba[:,:,i]=c.resize(z,(384,216),interpolation=c.INTER_AREA)
 p=P.stdin;p.write(rgba.tobytes());p.flush()
 g=np.frombuffer(P.stdout.read(24*14*4),np.uint8).reshape(14,24,4).astype(np.float32)
 f=c.resize((g[:,:,:2]-128)*.25,(384,216))
 y,x=np.mgrid[:216,:384]
 def corr(arr):
  v=np.float32(arr)
  return (v-c.GaussianBlur(v,(9,9),1.9))/(c.GaussianBlur((v-c.GaussianBlur(v,(9,9),1.9))**2,(7,7),1.5)+10)**.5
 q,z=[corr(rgba[:,:,i]) for i in range(2)]
 def cc(f):
  z2=c.remap(z,np.float32(f+np.stack([x,y],2)),None,c.INTER_LINEAR)
  return np.corrcoef(q.flatten(),z2.flatten())[0,1]
 if xy is not None: print("synthetic error:",np.percentile(np.linalg.norm(f-xy,axis=2),[10,50,80,95]))
 print("NCC",np.round([cc(0),cc(f)],3),flush=True)
for i in [0,1,2,48,75,90,100,150,180,210,240]:
 a=[]
 for j,V in enumerate([M,W]):
  V.set(c.CAP_PROP_POS_FRAMES,i)
  b=V.read()[1]
  if j==1:
   h,w=b.shape[:2]; b=b[int(.175*h):int(.825*h),int(.175*w):int(.825*w),:]
  a.append(c.flip(c.cvtColor(c.resize(b,(768,432),interpolation=c.INTER_AREA),c.COLOR_BGR2GRAY),0))
 test(a)
arr=a[0]
for dx,dy in [(0,0),(18,-23),(-10,8),(14,13)]:
 distorted=np.uint8(c.warpAffine(arr,np.array([[1.,0,dx*2],[0,1.,dy*2]]),(768,432))*.45+16)
 test([arr,distorted],np.array([dx,dy]))
test(a)
P.stdin.close()
P.wait()
