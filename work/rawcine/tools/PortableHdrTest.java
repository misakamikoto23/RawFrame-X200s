package lab.x200s.raw;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

/** Synthetic sensor bracket. Run with an empty scratch directory, optionally
 * passing "full" as the second argument for a 4032 x 3024 memory smoke test. */
public final class PortableHdrTest {
    private static final int[] DX={0,6,-4},DY={0,-2,4};
    private static final float[] IDENTITY={1,0,0,0,1,0,0,0,1};
    private static final int WHITE=4095;
    private static final float[] BLACK={62,65,63,67};
    private interface Action { void run()throws Exception; }
    private static void ok(boolean condition,String text){
        if(!condition)throw new AssertionError(text);
    }
    private static void reject(Action a)throws Exception{
        try{a.run();throw new AssertionError("expected IOException");}catch(IOException expected){}
    }
    private static void near(double actual,double expected,double tolerance,String reason){
        ok(Math.abs(actual-expected)<=tolerance,reason+" "+actual+" != "+expected);
    }
    private static float[] gains(int cfa){
        float[] wb={1,1,1,1};
        wb[cfa]=2;wb[cfa^3]=1.8f;
        return wb;
    }
    private static float scene(int x,int y,int phase,int n){
        if(y>=72&&y<136){
            if(x>=24&&x<72)return 1.65f;
            if(x>=72&&x<120)return 3.20f;
            if(x>=120&&x<168)return phase==0?4.4f:phase==3?.18f:.07f;
            if(x>=168&&x<216)return n==0?.13f:.41f;
            if(x>=216&&x<264)return .25f;
            if(x>=264&&x<312)return n==2?.05f:.04f;
        }
        // Reproducible texture at a mix of frequencies.
        int hash=(x/6)*73+(y/8)*31+(x/4)*(y/4)*19;
        return .055f+(hash&255)*.00155f;
    }
    private static PortableHdrMerge.Frame[] bracket(int w,int h,int cfa,boolean mismatch)throws IOException{
        PortableHdrMerge.Frame[] all=new PortableHdrMerge.Frame[3];
        float[] gain=gains(cfa);
        for(int n=0;n<3;n++){
            int white=n==1?4080:WHITE;
            float[] black={BLACK[0]+n,BLACK[1]+n,BLACK[2]+n,BLACK[3]+n};
            float exposure=n==0?1:n==1?.5f:2;
            ByteBuffer data=ByteBuffer.allocateDirect(w*h*2).order(ByteOrder.LITTLE_ENDIAN);
            for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                int site=(y&1)*2+(x&1);
                float v=scene(x-DX[n],y-DY[n],site^cfa,n);
                if(mismatch&&n==1)v=1.7f;
                float level=black[site]+exposure*(white-black[site])*v/gain[site];
                data.putShort((short)Math.min(Math.round(level),white));
            }
            data.flip();
            all[n]=new PortableHdrMerge.Frame(data,black,white,100+n,(long)(1_000_000*exposure),100);
        }
        return all;
    }
    private static double sample(RandomAccessFile in,int w,int x,int y,int c)throws IOException{
        in.seek(ShiftDng.HEADER+6L*(y*w+x)+2*c);
        return (in.readUnsignedByte()+256*in.readUnsignedByte())/8192.;
    }
    private static ShiftDng writer(File dir,int w,int h)throws IOException{
        return new ShiftDng(dir,"PORT_20261010_121314_001_Linear.dng",w,h,6,"",3,true,1700000000000L,1000000L,100,"Sony","Synthetic");
    }
    private static void test(File dir,int w,int h,int cfa)throws Exception{
        PortableHdrMerge.Frame[] all=bracket(w,h,cfa,false);
        PortableHdrMerge merge=new PortableHdrMerge(w,h,cfa,all,gains(cfa),IDENTITY);
        PortableHdrMerge.Preview preview=new PortableHdrMerge.Preview(w,h);
        File out;
        try(ShiftDng d=writer(dir,w,h)){
            merge.render(d,preview,()->{});
            for(int i=1;i<3;i++){
                ok(all[i].dx==DX[i]&&all[i].dy==DY[i],"displacement "+all[i].dx+" "+all[i].dy);
                ok(merge.accepted[i]>merge.accepted[0]*.7,"too few good cells");
            }
            out=d.finish();
        }
        ok(out.length()==ShiftDng.HEADER+6L*w*h,"size");
        ok(HistoryDng.linear(out.toPath()),"history recognition");
        try(RandomAccessFile in=new RandomAccessFile(out,"r")){
            byte[] bytes=new byte[ShiftDng.HEADER];
            in.readFully(bytes);
            String header=new String(bytes,StandardCharsets.ISO_8859_1);
            ok(header.contains("RawFrame Portable HDR\0")&&header.contains("Sony Synthetic RawFrame Portable Linear 709\0")
                &&!header.contains("vivo")&&!header.contains("X200s"),"metadata");
            for(int channel=0;channel<3;channel++){
                near(sample(in,w,48,100,channel),1.65,.003,"short exposure highlight");
                near(sample(in,w,96,100,channel),3.20,.003,"clipped neutral");
                near(sample(in,w,192,100,channel),.13,.002,"moving subject");
                near(sample(in,w,240,100,channel),.25,.002,"midtone");
                double shadow=sample(in,w,288,100,channel);
                ok(shadow>.043&&shadow<.05,"long exposure contribution "+shadow);
            }
            near(sample(in,w,144,100,1),.07,.002,"red light green");
            near(sample(in,w,144,100,2),.18,.002,"red light blue");
            ok(sample(in,w,144,100,0)>3.95,"red light red");
        }
        ok((preview.nv21[w*100+48]&255)>(preview.nv21[w*100+240]&255),"tone curve");
        ok((preview.nv21[w*100+96]&255)>(preview.nv21[w*100+48]&255),"highlight separation");
        near(preview.nv21[w*h+w*50+96]&255,128,1,"neutral Cr");
        near(preview.nv21[w*h+w*50+97]&255,128,1,"neutral Cb");
        Files.delete(out.toPath());
    }
    private static void invalid(File dir)throws Exception{
        int w=328,h=242;
        PortableHdrMerge.Frame[] all=bracket(w,h,0,true);
        PortableHdrMerge bad=new PortableHdrMerge(w,h,0,all,gains(0),IDENTITY);
        try(ShiftDng d=writer(dir,w,h)){
            reject(()->bad.render(d,null,()->{}));
            reject(()->bad.render(d,null,()->{throw new IOException("thermal");}));
        }
        ok(dir.list().length==0,"partial published");
        ByteBuffer raw=ByteBuffer.allocate(8);
        reject(()->new PortableHdrMerge.Frame(raw,BLACK,WHITE,101,1_000_000,100).verify(all[0],1));
        reject(()->new PortableHdrMerge.Frame(raw,BLACK,WHITE,101,250_000,200).verify(all[0],1));
        reject(()->new PortableHdrMerge.Frame(raw,BLACK,WHITE,100,500_000,100).verify(all[0],1));
        reject(()->new PortableHdrMerge.Frame(raw,BLACK,WHITE,101,500_000,100).verify(all[0],2));
        reject(()->new PortableHdrMerge.Frame(raw,BLACK,WHITE,101,500_000,0));
        reject(()->new PortableHdrMerge(328,240,0,all,gains(0),IDENTITY));
        reject(()->new PortableHdrMerge(328,242,4,all,gains(0),IDENTITY));
        reject(()->new PortableHdrMerge(328,242,0,all,gains(0),new float[9]));
    }
    private static void buffers()throws Exception{
        PortableHdrMerge.Preview big=new PortableHdrMerge.Preview(4202,3402);
        ok(big.width==2100&&big.height==1700,"even NV21 preview");
        short[] rgb=new short[4202*3*24];
        for(int y=0;y<24;y+=2)for(int x=0;x<4202;x+=2)
            for(int c=0;c<3;c++)rgb[(y*4202+x)*3+c]=8192;
        big.add(0,24,rgb);big.add(3384,18,rgb);
        int luma=big.nv21[0]&255;
        ok(luma>140&&luma<165&&(big.nv21[2100*1700-1]&255)==luma,"preview box filter");
        for(int bits:new int[]{10,12,16}){
            int stride=8*bits/8+8;
            byte[] packed=new byte[stride*2];Arrays.fill(packed,(byte)255);
            PackedBayer sensor=new PackedBayer(ByteBuffer.wrap(packed),8,2,stride,bits);
            ByteBuffer dst=ByteBuffer.allocate(42);dst.position(5);dst.limit(37);
            sensor.unpackTo(dst);
            ok(dst.position()==5&&dst.limit()==37&&dst.order()==ByteOrder.BIG_ENDIAN,"caller state");
            ok(dst.get(4)==0&&dst.array()[37]==0,"bounds");
            ShortBuffer words=dst.slice().order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
            while(words.hasRemaining())ok((words.get()&65535)==(1<<bits)-1,"bit depth");
            reject(()->sensor.unpackTo(dst.asReadOnlyBuffer()));
            reject(()->sensor.unpackTo(ByteBuffer.allocate(31)));
        }
    }
    public static void main(String[] args)throws Exception{
        File dir=new File(args[0]);ok(dir.isDirectory()&&dir.list().length==0,"use empty scratch directory");
        buffers();invalid(dir);
        for(int cfa=0;cfa<4;cfa++)test(dir,328,242,cfa);
        if(args.length>1&&args[1].equals("full"))test(dir,4032,3024,1);
        System.out.println("Portable HDR passed: 4 CFA phases, 3-level exposure, shifts, motion, clipping, JPEG planes, DNG metadata, rejection and unpack buffers.");
    }
}
