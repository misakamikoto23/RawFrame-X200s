package lab.x200s.raw;

import java.io.*;
import java.nio.*;
import java.nio.file.Files;

/** Samples a continuous test target on known translated Bayer lattices. The
 * baseline is one actual exposure, bilinearly sampled on the same 2x grid.
 * This compares reconstruction error, not a physical lens resolution claim. */
public final class PortableShiftMergeTest {
    private static final int W=328,H=242;
    private static final float[] IDENTITY={1,0,0,0,1,0,0,0,1};
    private static void ok(boolean pass,String why){if(!pass)throw new AssertionError(why);}
    private static float[] gains(int cfa){
        float[] g={1,1.04f,1.04f,1};
        g[cfa]=2;g[cfa^3]=1.8f;return g;
    }
    private static double target(double x,double y,int color,int n,int stops){
        if(y>68&&y<121){
            if(x>25&&x<69)return 1.65;
            if(x>72&&x<126)return 3.2;
            if(x>130&&x<182)return color==0?4.4:color==3?.18:.07;
            if(x>187&&x<239)return n==0?.13:.41;
            if(x>245&&x<307)return .24;
        }
        if(y>130&&y<158){
            if(x>24&&x<80)return color==0?1.75*(1<<stops):color==3?.16:.08;
            if(x>88&&x<144)return 1.4*(1<<stops);
            if(x>152&&x<208)return .0018;
            if(x>216&&x<280)return .008;
        }
        if(y>183)return .29+.12*Math.sin(2*Math.PI*(.315*x+.072*y))+.07*Math.sin(2*Math.PI*(.17*x-.262*y));
        return (stops>1?.23:1)*(.255+.072*Math.sin(.263*x+.394*y)+.085*Math.sin(.413*x-.278*y)
            +.031*Math.cos(.188*x-.153*y)+.04*Math.sin(.003*x*y+.02*x));
    }
    private static PortableHdrMerge.Frame[] inputs(int n,int cfa,boolean still,int stops)throws Exception{
        PortableHdrMerge.Frame[] frames=new PortableHdrMerge.Frame[n];
        float[] wb=gains(cfa);
        for(int i=0;i<n;i++){
            int phase=i*7%16;
            double dx=still||i==0?0:(phase%4)*.5+2*(i%5-2);
            double dy=still||i==0?0:(phase/4)*.5+2*((i*3)%7-3);
            double exposure=n!=48||i%3==0?1:i%3==1?1./(1<<stops):(1<<stops);
            int white=4095-i;
            float[] black={62+i,63+i,64+i,67+i};
            ByteBuffer b=ByteBuffer.allocateDirect(2*W*H).order(ByteOrder.LITTLE_ENDIAN);
            for(int y=0;y<H;y++)for(int x=0;x<W;x++){
                int s=2*(y&1)+(x&1);
                double value=target(x-dx,y-dy,s^cfa,i,stops)*exposure/wb[s];
                b.putShort((short)Math.min(white,Math.round(black[s]+(white-black[s])*value)));
            }
            b.flip();
            frames[i]=new PortableHdrMerge.Frame(b,black,white,1000+i,(long)(10000000*exposure),200);
        }
        return frames;
    }
    private static double linear(ShortBuffer rgb,int x,int y,int c,int unit){
        return (rgb.get((y*2*W+x)*3+c)&65535)/(double)unit;
    }
    private static double sample(PortableHdrMerge.Frame ref,int x,int y,int site,float gain){
        return ref.value(y*W+x,site)*gain;
    }
    private static double single(PortableHdrMerge.Frame ref,double x,double y,int site,float gain){
        int x0=(int)Math.floor((x-(site&1))/2)*2+(site&1),y0=(int)Math.floor((y-(site>>1))/2)*2+(site>>1);
        double a=(x-x0)/2,b=(y-y0)/2;
        return (1-a)*(1-b)*sample(ref,x0,y0,site,gain)+a*(1-b)*sample(ref,x0+2,y0,site,gain)
            +(1-a)*b*sample(ref,x0,y0+2,site,gain)+a*b*sample(ref,x0+2,y0+2,site,gain);
    }
    private static void spot(ShortBuffer rgb,int unit,int y,int x,int channel,double v,double tolerance){
        double measured=linear(rgb,x*2,2*y,channel,unit);
        ok(Math.abs(measured-v)<=tolerance,"channel "+channel+" x="+x+" value="+measured+" target="+v);
    }
    private static int readUnit(ByteBuffer bytes){
        int start=bytes.getInt(4),entries=bytes.getShort(start)&65535;
        for(int i=0;i<entries;i++){
            int pos=start+2+i*12;
            if((bytes.getShort(pos)&65535)==50730){
                int offset=bytes.getInt(pos+8);
                double ev=bytes.getInt(offset)/(double)bytes.getInt(offset+4);
                return (int)Math.round(65536/Math.pow(2,ev));
            }
        }
        throw new AssertionError("Missing DNG BaselineExposure");
    }
    private static ShiftDng writer(File dir,int n,int stops)throws IOException{
        return new ShiftDng(dir,"PORT_20261010_121314_001_Linear.dng",2*W,2*H,1,"",n,n==48,
                            1700000000000L,10000000L,200,"Synthetic","Moving lattice",2+stops);
    }
    private static void run(File dir,int n,int cfa,int stops)throws Exception{
        PortableHdrMerge.Frame[] frames=inputs(n,cfa,false,stops);
        float[] wb=gains(cfa);
        PortableShiftMerge merge=new PortableShiftMerge(W,H,cfa,frames,wb,IDENTITY,stops);
        PortableHdrMerge.Preview preview=PortableHdrMerge.Preview.shift(W,H,stops+2,128L<<20);
        File out;
        try(ShiftDng dng=writer(dir,n,stops)){
            merge.render(dng,preview,()->{});
            out=dng.finish();
        }
        ok(out.length()==ShiftDng.HEADER+24*W*H,"DNG dimensions");
        ok(preview.width==2*W&&preview.height==2*H&&preview.complete(),"incomplete full-size JPEG input");
        ByteBuffer bytes=ByteBuffer.wrap(Files.readAllBytes(out.toPath())).order(ByteOrder.LITTLE_ENDIAN);
        int unit=readUnit(bytes);
        ok(unit==(8192>>(stops-1)),"DNG baseline vs exposure bracket");
        bytes.position(ShiftDng.HEADER);
        ShortBuffer rgb=bytes.asShortBuffer();
        for(int c=0;c<3;c++){
            spot(rgb,unit,94,213,c,.13,.002);
            spot(rgb,unit,94,280,c,.24,.002);
            if(n==48){
                spot(rgb,unit,94,48,c,1.65,.006);spot(rgb,unit,94,96,c,3.2,.008);
                spot(rgb,unit,144,116,c,1.4*(1<<stops),.01);
                spot(rgb,unit,144,180,c,.0018,.0005);
                spot(rgb,unit,144,250,c,.008,.0005);
            }
        }
        if(n==48){
            spot(rgb,unit,94,156,0,stops==1?4:4.4,.012);spot(rgb,unit,94,156,1,.07,.004);spot(rgb,unit,94,156,2,.18,.004);
            spot(rgb,unit,144,52,0,1.75*(1<<stops),.012);
            spot(rgb,unit,144,52,1,.08,.004);spot(rgb,unit,144,52,2,.16,.004);
            int mid=preview.nv21[188*preview.width+560]&255;
            ok(mid>148&&mid<155,"preview scaling "+mid);
            ok((preview.nv21[288*preview.width+232]&255)>235,"preview highlight wrap");
            ok(merge.accepted[0]>=2&&merge.accepted[1]>=2&&merge.accepted[2]>=2,"exposure lanes");
        }
        ok((preview.nv21[188*preview.width+96]&255)>(preview.nv21[188*preview.width+560]&255),"preview");
        for(int i=0;i<preview.width*preview.height;i++)ok((preview.nv21[i]&255)!=0,"missing stripe");
        double reference=0,fused=0;int points=0;
        for(int y=384;y<2*H-30;y++)for(int x=40;x<2*W-40;x++){
            double sx=(x-.5)/2,sy=(y-.5)/2,truth=target(sx,sy,0,0,stops);
            for(int c=0;c<3;c++){
                int site=cfa^(c==2?3:c);
                double base=single(frames[0],sx,sy,site,wb[site]);
                if(c==1)base=.5*(base+single(frames[0],sx,sy,site^3,wb[site^3]));
                double diff=linear(rgb,x,y,c,unit)-truth;
                reference+=(base-truth)*(base-truth);fused+=diff*diff;points++;
            }
        }
        System.out.printf(java.util.Locale.US,"%d frames, CFA %d, unit %d, aligned %d, coverage %.3f, RGB RMSE %.5f -> %.5f%n",
            n,cfa,unit,merge.align.used,merge.align.coverage,Math.sqrt(reference/points),Math.sqrt(fused/points));
        ok(fused<reference*.60,"insufficient measured reconstruction benefit");
        Files.delete(out.toPath());
    }
    // The first exposure is blank. All remaining images are samples of the
    // same chart at different roll angles, focal lengths and translations.
    // Evaluate in the chosen reference's coordinates, including stripe seams.
    private static double chart(double x,double y){
        return .28+.071*Math.sin(.29*x+.44*y)+.058*Math.sin(.44*x-.26*y)
            +.033*Math.cos(.137*x-.174*y)+.055*Math.sin(1.37*x+.41*y)
            +.037*Math.sin(.295*x-1.16*y);
    }
    private static void handheld(File dir)throws Exception{
        final int n=16,cfa=1;
        final double cx=.5*(W-1),cy=.5*(H-1);
        PortableHdrMerge.Frame[] frames=new PortableHdrMerge.Frame[n];
        float[] wb=gains(cfa),black={64,59,63,67};
        double[] dx=new double[n],dy=new double[n],u=new double[n],v=new double[n];
        for(int i=0;i<n;i++){
            int phase=(i*7)%16;
            dx[i]=.5*(phase%4)+2*(i%5-2);dy[i]=.5*(phase/4)+2*((i*3)%7-3);
            double angle=.0047*Math.sin(1.43*i),scale=1+.0022*Math.cos(.73*i);
            u[i]=Math.cos(angle)/scale;v[i]=Math.sin(angle)/scale;
            ByteBuffer b=ByteBuffer.allocate(2*W*H).order(ByteOrder.LITTLE_ENDIAN);
            for(int y=0;y<H;y++)for(int x=0;x<W;x++){
                int s=2*(y&1)+(x&1);
                double a=x-cx-dx[i],d=y-cy-dy[i];
                double val=i==0?0:chart(cx+u[i]*a+v[i]*d,cy-v[i]*a+u[i]*d);
                b.putShort((short)Math.round(black[s]+(4095-black[s])*val/wb[s]));
            }
            b.flip();
            frames[i]=new PortableHdrMerge.Frame(b,black,4095,4000+i,10000000,200);
        }
        PortableShiftMerge m=new PortableShiftMerge(W,H,cfa,frames,wb,IDENTITY);
        File out;
        try(ShiftDng dng=writer(dir,n,1)){
            m.render(dng,null,()->{});out=dng.finish();
        }
        int r=m.align.reference;
        ok(r>0&&!m.align.valid[0]&&m.align.valid[r],"used blank first frame");
        int affine=0;
        for(int i=0;i<n;i++)if(m.align.valid[i]&&Math.abs(m.align.xy[i])+Math.abs(m.align.xx[i])>.0008)affine++;
        ok(affine>=7,"too few affine frames "+affine);
        ByteBuffer bytes=ByteBuffer.wrap(Files.readAllBytes(out.toPath())).order(ByteOrder.LITTLE_ENDIAN);
        bytes.position(ShiftDng.HEADER);
        ShortBuffer rgb=bytes.asShortBuffer();
        double error=0;int points=0;
        for(int y=28;y<2*H-28;y++)for(int x=28;x<2*W-28;x++){
            double a=(x-.5)/2-cx-dx[r],d=(y-.5)/2-cy-dy[r];
            double val=chart(cx+u[r]*a+v[r]*d,cy-v[r]*a+u[r]*d);
            for(int c=0;c<3;c++){
                double diff=linear(rgb,x,y,c,8192)-val;
                error+=diff*diff;points++;
            }
        }
        double rms=Math.sqrt(error/points);
        System.out.printf(java.util.Locale.US,"Handheld reference %d, %d affine frames, RGB RMSE %.5f%n",r,affine,rms);
        // Also require accurate reconstruction on the known target. Merely
        // accepting the frames but ignoring their affine terms causes blur.
        ok(rms<.0135,"incorrect affine projection "+rms);
        Files.delete(out.toPath());
    }
    private static void invalid(File dir)throws Exception{
        PortableHdrMerge.Frame[] frames=inputs(16,0,true,1);
        PortableShiftMerge merge=new PortableShiftMerge(W,H,0,frames,gains(0),IDENTITY);
        try(ShiftDng dng=writer(dir,16,1)){
            try{merge.render(dng,null,()->{});throw new AssertionError("accepted duplicate frames");}
            catch(IOException expected){ok(expected.getMessage().contains("位移"),"unexpected refusal "+expected);}
        }
        PortableShiftMerge cancel=new PortableShiftMerge(W,H,0,inputs(16,0,false,1),gains(0),IDENTITY);
        try(ShiftDng dng=writer(dir,16,1)){
            try{
                cancel.render(dng,null,()->{if(cancel.status.startsWith("融合 ")&&!cancel.status.equals("融合 0%"))
                    throw new IOException("thermal");});
                throw new AssertionError("ignored cancellation");
            }catch(IOException expected){ok("thermal".equals(expected.getMessage()),expected.toString());}
        }
        ok(dir.list().length==0,"incomplete file left behind");
    }
    public static void main(String[] args)throws Exception{
        File dir=new File(args[0]);ok(dir.isDirectory()&&dir.list().length==0,"pass empty scratch directory");
        int[] counts={16,32,48,64};
        for(int i=0;i<counts.length;i++)run(dir,counts[i],i,1);
        run(dir,48,1,2);run(dir,48,3,3);
        invalid(dir);handheld(dir);
        System.out.println("Portable super-resolution passed: 4 CFA, HDR +/-1/2/3 EV, affine motion, alternate reference, sub-pixel sampling, cancellation and duplicate rejection");
    }
}
