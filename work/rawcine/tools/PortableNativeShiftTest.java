package lab.x200s.raw;

import java.io.*;
import java.nio.*;
import java.nio.file.Files;
import java.util.*;
import static lab.x200s.raw.PortableHdrMerge.*;

/** Exercises the real JNI entry points, including the multi-threaded RGB16 writer.
 * Build portable_shift.cpp into the host's rawshift shared library first.
 * Pass a fresh scratch directory and optionally "full" for the 50 MP run. */
public final class PortableNativeShiftTest {
    static void check(boolean ok,String text){if(!ok)throw new AssertionError(text);}
    static final float[] matrix={1,0,0,0,1,0,0,0,1};
    static final float[] texture=new float[1<<20];
    static {
        Random random=new Random(345);
        for(int i=0;i<texture.length;i++)texture[i]=random.nextFloat()-.5f;
    }
    static double noise(double x,double y){
        x+=1024;y+=1024;
        int a=(int)x,b=(int)y,p=(a+1024*b)&1048575;
        double u=x-a,v=y-b;
        u=u*u*(3-2*u);v=v*v*(3-2*v);
        return ((1-u)*texture[p]+u*texture[(p+1)&1048575])*(1-v)+
                ((1-u)*texture[(p+1024)&1048575]+u*texture[(p+1025)&1048575])*v;
    }
    static void sequence(File root,int w,int h,int n,int cfa,int stops,boolean cancel)throws Exception{
        Frame[] frames=new Frame[n];float[][] levels=new float[n][];
        boolean hdr=n==48;
        float[] wb={1,1,1,1};wb[cfa]=1.7f;wb[cfa^3]=1.4f;
        for(int i=0;i<n;i++){
            int phase=(7*i)%16;
            double x0=.5*(phase%4),y0=.5*(phase/4);
            double exp=!hdr||i%3==0?1:i%3==1?1./(1<<stops):1<<stops;
            int max=cfa==0?1023:cfa==1?4095:cfa==2?16383:65535;
            int white=max-i%3;
            float[] black={62,63,64,65};
            ByteBuffer plane=ByteBuffer.allocateDirect(2*w*h).order(ByteOrder.LITTLE_ENDIAN);
            ShortBuffer raw=plane.asShortBuffer();
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                int site=2*(y&1)+(x&1);
                double u=x-x0,v=y-y0;
                double value=(.28+.18*noise(u/41,v/41)+.14*noise(u/17,v/17)+.09*noise(u/6,v/6));
                if(hdr)value*=1.15/(1<<stops);
                if(u>w*.38&&u<w*.58&&v>h*.48&&v<h*.62)value=hdr?1.3:.35;
                double signal=value*exp/wb[site];
                raw.put((short)Math.min(white,Math.round(black[site]+(white-black[site])*signal)));
            }
            frames[i]=new Frame(plane,black,white,9000+i,(long)(8_000_000L*exp),200);
            levels[i]=PortableNativeShift.calibration(frames[i],wb,matrix);
        }
        PortableNativeShift grid=new PortableNativeShift(w,h,cfa,frames,levels,stops);
        grid.register(()->{});
        PortableShiftAlign a=grid.align;
        check(a.used>=n*3/4,"unexpected frame loss "+a.used+" / "+n);
        check(!hdr||a.reference%3==0,"wrong reference");
        Preview p=Preview.shift(w,h,2+stops,512L<<20);
        String name="test-"+w+"-"+n+"-"+cfa+"-"+stops+(cancel?"-stop":"");
        File out=new File(root,name+".dng");
        try(ShiftDng d=new ShiftDng(root,out.getName(),2*w,2*h,1,"",a.used,hdr,1,
                frames[a.reference].time,frames[a.reference].iso,"lab","synthetic",stops+2)){
            try{
                grid.render(d,p,()->{if(cancel)throw new IOException("cancelled");});
                check(!cancel,"ignored cancellation");
            }catch(IOException e){
                if(!cancel||!"cancelled".equals(e.getMessage()))throw e;
                return;
            }
            check(p.complete()&&p.width==2*w&&p.height==2*h,"incomplete JPEG input");
            check(grid.supportPercent()>0&&grid.supportPercent()<=100,"support");
            d.finish();
        }finally{
            if(cancel)check(!out.exists(),"published cancelled image");
        }
        check(out.length()==ShiftDng.HEADER+24L*w*h,"RGB16 size");
        try(RandomAccessFile f=new RandomAccessFile(out,"r")){
            f.seek(ShiftDng.HEADER+(h*2L*w+w)*6L);
            for(int channel=0;channel<3;channel++){
                int code=f.readUnsignedByte()+256*f.readUnsignedByte();
                double sample=code/(double)(65536>>(stops+2));
                check(Math.abs(sample-(hdr?1.3:.35))<.055,"white highlight "+sample);
            }
        }
        if(w>=4000)Files.write(new File(root,name+".nv21").toPath(),p.nv21);
        System.out.printf(Locale.US,"%s ref=%d %d/%d local=%.1f%% %dx%d%n",name,a.reference,a.used,n,
            grid.supportPercent(),p.width,p.height);
    }
    public static void main(String[] args)throws Exception{
        check(PortableNativeShift.available(),"missing rawshift JNI library");
        check(!PortableNativeShift.supports(129,256,16)&&!PortableNativeShift.supports(640,480,17),"invalid layout");
        File root=new File(args[0]);Files.createDirectories(root.toPath());
        boolean[] valid=new boolean[16];Arrays.fill(valid,true);
        float[] x=new float[16],y=new float[16],q=new float[16];
        String[] sparse=new String[16];Arrays.fill(sparse,"consensus");x[0]=-24.3f;y[0]=24.5f;
        check(PortableNativeShift.isolated(valid,x,y,q,sparse,9)[0],"isolated periodic mismatch");
        for(int i=0;i<16;i++){x[i]=13*i;y[i]=0;}
        for(boolean flag:PortableNativeShift.isolated(valid,x,y,q,sparse,9))check(!flag,"legitimate fast drift");
        for(int c=0;c<4;c++)sequence(root,642,482,c==0?16:c==1?32:c==2?64:16,c,1,false);
        for(int a=1;a<=3;a++)sequence(root,642,482,48,a,a,false);
        sequence(root,642,482,16,1,1,true);
        if(args.length>1&&"full".equals(args[1]))sequence(root,4096,3072,16,1,1,false);
    }
}
