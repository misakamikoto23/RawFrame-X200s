package lab.x200s.raw;

import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/** Host test. Compile the app against the SDK and run this class with
 * android.jar on the class path. All tested entry points use plain Java. */
public final class PortableShiftIoTest {
    interface Action {void run()throws Exception;}
    private static void ok(boolean b,String text){if(!b)throw new AssertionError(text);}
    private static void reject(Action a)throws Exception{
        try{a.run();}catch(IOException e){return;}
        throw new AssertionError("Expected IOException");
    }
    private static void sizing(){
        int w=4032,h=3024;
        for(int n:ShiftBracket.MODES){
            ok(PortableShift.fits(w,h,n,true),"64 bit");
            ok(PortableShift.fits(w,h,n,false)==(n==16),"32 bit");
            long minimum=(4L*n+24)*w*h;
            ok(PortableShift.bytes(w,h,n)>=minimum,"space estimate");
        }
        ok(PortableShift.bytes(6000,4000,64)>Integer.MAX_VALUE,"64 bit offset");
        ok(PortableShift.fits(6000,4000,64,true),"24 MP");
        ok(!PortableShift.fits(6100,4300,16,true),"oversize");
        ok(!PortableShift.fits(w,h,8,true),"invalid sequence");
        ok(!PortableShift.fits(w-1,h,64,true),"CFA alignment");
    }
    private static PortableHdrMerge.Frame frame(long t,int iso)throws IOException{
        return new PortableHdrMerge.Frame(ByteBuffer.allocate(8),new float[4],4095,1000,t,iso);
    }
    private static void exposure()throws Exception{
        PortableHdrMerge.Frame ref=frame(1000000,100);
        PortableHdrMerge.Frame same=frame(500000,200);
        ok(PortableShiftAlign.exposure(ref,same,1,false,1)&&same.relative==1f,"exposure normalization");
        for(long time:new long[]{720000,800000,1180000,1200000,1400000}){
            PortableHdrMerge.Frame measured=frame(time,100);
            ok(PortableShiftAlign.exposure(ref,measured,1,false,1)&&measured.relative==1000000f/time,
                "within half a stop");
        }
        ok(!PortableShiftAlign.exposure(ref,frame(700000,100),3,false,1),"bright outlier");
        ok(!PortableShiftAlign.exposure(ref,frame(1420000,100),4,false,1),"dark outlier");
        for(int span=1;span<=3;span++)for(int i=1;i<48;i++){
            long time=i%3==0?1000000:i%3==1?1000000>>span:1000000<<span;
            PortableHdrMerge.Frame f=frame(time,100);
            ok(PortableShiftAlign.exposure(ref,f,i,true,span)&&f.relative==1000000f/time,"HDR ratio");
        }
        ok(!PortableShiftAlign.exposure(ref,frame(500000,100),1,true,3),"wrong span");
        ok(!PortableShiftAlign.exposure(ref,frame(2000000,100),1,true,1),"wrong lane");
        ok(!PortableShiftAlign.exposure(ref,frame(250000,200),1,true,1),"wrong ISO");
    }
    private static void stage(File dir)throws Exception{
        File file=new File(dir,"test-bayer.bin");
        int w=260,h=194;
        int bytes=2*w*h;
        ByteBuffer block=ByteBuffer.allocateDirect(w*2*64);
        try(FileChannel ch=FileChannel.open(file.toPath(),StandardOpenOption.CREATE_NEW,StandardOpenOption.READ,
                StandardOpenOption.WRITE)){
            int index=0;
            for(int bits:new int[]{16,10,12}){
                int row=w*bits/8,stride=row+13;
                byte[] bytesIn=new byte[5+stride*(h-1)+row+1];
                Arrays.fill(bytesIn,(byte)43);
                for(int y=0;y<h;y++)Arrays.fill(bytesIn,5+y*stride,5+y*stride+row,(byte)(y%2==0?255:0));
                ByteBuffer src=ByteBuffer.wrap(bytesIn,5,bytesIn.length-6);
                PortableHdr.writePlane(ch,src,w,h,stride,bits,index,block,()->false);
                ok(src.position()==5&&src.limit()==bytesIn.length-1,"input bounds changed");
                ok(ch.size()==(index+1L)*bytes,"appended bytes");
                index++;
            }
            ByteBuffer out=ByteBuffer.allocate(bytes*3).order(ByteOrder.LITTLE_ENDIAN);
            ch.position(0);
            while(out.hasRemaining())ok(ch.read(out)>0,"short staging file");
            out.flip();
            for(int bits:new int[]{16,10,12})for(int y=0;y<h;y++)for(int x=0;x<w;x++){
                int expect=(y%2==0?(1<<bits)-1:0);
                ok((out.getShort()&65535)==expect,"staged sensor sample");
            }
            ByteBuffer input=ByteBuffer.allocate(bytes);
            reject(()->PortableHdr.writePlane(ch,input,w,h,w*2,16,1,block,()->false));
            reject(()->PortableHdr.writePlane(ch,input,w,h,w*2+4,16,3,block,()->false));
            reject(()->PortableHdr.writePlane(ch,input,w,h,w*2,16,3,block,()->true));
            ok(ch.size()==3L*bytes,"out-of-order, bad stride or cancellation changed file");
            // Compact planes are already unpacked by the DNG path. The same
            // direct view can be staged with no intermediate copy or scratch.
            ByteBuffer intact=ByteBuffer.allocateDirect(bytes+16);
            intact.position(7);intact.limit(7+bytes);
            while(intact.hasRemaining())intact.put((byte)(intact.position()*19));
            intact.position(7);intact.mark();
            PortableHdr.writePlane(ch,intact.asReadOnlyBuffer(),w,h,w*2,16,3,null,()->false);
            ok(ch.size()==4L*bytes&&intact.position()==7&&intact.limit()==bytes+7,"direct compact staging");
            ch.position(3L*bytes);
            ByteBuffer staged=ByteBuffer.allocate(bytes);
            while(staged.hasRemaining())ok(ch.read(staged)>0,"short compact file");
            staged.flip();ok(staged.equals(intact),"compact byte identity");
            int[] polls={0};
            reject(()->PortableHdr.writePlane(ch,intact,w,h,w*2,16,4,null,()->++polls[0]==2));
            ok(ch.size()==4L*bytes+64*2*w&&intact.position()==7,"cancel between strips");
            intact.reset();
        }
        Files.delete(file.toPath());
    }
    private static void header(File dir)throws Exception{
        int w=520,h=388;
        for(int n:ShiftBracket.MODES){
            File file;
            try(ShiftDng dng=new ShiftDng(dir,"PORT_20261201_010101_012_Linear.dng",w,h,8,"",n,n==48,
                1700000000000L,50_000_000L,100,"Sony","Synthetic")){
                dng.write(0,h,ByteBuffer.allocateDirect(w*h*6));
                file=dng.finish();
            }
            ok(HistoryDng.linear(file.toPath()),"history failed");
            String header=new String(Files.readAllBytes(file.toPath()),0,ShiftDng.HEADER,StandardCharsets.US_ASCII);
            ok(header.contains("RawFrame Portable Shift\0")&&header.contains("Sony Synthetic RawFrame Portable Linear 709\0"),
                    "software or camera");
            ok(header.contains("RawFrame HDR Portable Shift, ")==(n==48),"HDR label");
            ok(header.contains(n+" registered frames"),"registered count");
            Files.delete(file.toPath());
        }
    }
    public static void main(String[] args)throws Exception{
        File dir=new File(args[0]);
        ok(dir.isDirectory()&&dir.list().length==0,"needs empty scratch directory");
        sizing();exposure();stage(dir);header(dir);
        ok(dir.list().length==0,"scratch files remain");
        System.out.println("Portable Shift I/O passed: sizing, exposures, cancellation, staged RAW10/12/16 and all four DNG variants.");
    }
}
