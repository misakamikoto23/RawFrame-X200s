package lab.x200s.raw;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.WritableByteChannel;
import java.util.Arrays;
import java.util.Random;

/** JDK-only regression tests for Android RAW10, RAW12 and RAW_SENSOR row layout. */
public final class PackedBayerTest {
    private interface Trial {void run()throws IOException;}
    private static void rejected(Trial t)throws IOException{
        try{t.run();}catch(IOException expected){return;}
        throw new AssertionError("bad input accepted");
    }
    private static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}

    private static void verify(int bits,int w,int h,byte[] packed,int pad,int[] codes)throws IOException{
        int row=w*bits/8,stride=row+pad,start=7;
        check(codes.length==w*h&&packed.length==h*row,"fixture size");
        ByteBuffer in=ByteBuffer.allocateDirect(start+h*stride+12);
        for(int i=0;i<in.capacity();i++)in.put((byte)0xef);
        for(int y=0;y<h;y++){
            in.position(start+y*stride);
            in.put(packed,y*row,row);
        }
        int end=start+(h-1)*stride+row;
        in.limit(end);in.position(start);in.mark();
        PackedBayer raw=new PackedBayer(in.asReadOnlyBuffer(),w,h,stride,bits);
        ByteBuffer out=raw.unpack();
        check(out.position()==0&&out.remaining()==2*w*h&&out.isDirect(),"DNG buffer");
        check(out.order()==ByteOrder.LITTLE_ENDIAN,"endianness");
        for(int code:codes){
            int actual=(out.get()&255)|((out.get()&255)<<8);
            if(code!=actual)throw new AssertionError("RAW"+bits+" "+code+" != "+actual);
        }
        // Streaming strips can be any size, including odd single rows of
        // an otherwise valid packed input. Exercise reverse-order reuse.
        ByteBuffer strip=ByteBuffer.allocateDirect(3+2*w*7+1).order(ByteOrder.LITTLE_ENDIAN);
        for(int y=h-1;y>=0;y-=7){
            int count=Math.min(7,y+1),first=y+1-count;
            strip.limit(3+2*w*count).position(3);strip.mark();
            raw.unpackRows(first,count,strip);
            check(strip.position()==3&&strip.remaining()==2*w*count,"strip state");
            for(int i=first*w;i<(y+1)*w;i++)check((strip.getShort()&65535)==codes[i],"strip sample");
            strip.reset();
        }
        rejected(()->raw.unpackRows(-1,1,strip));
        rejected(()->raw.unpackRows(0,0,strip));
        rejected(()->raw.unpackRows(h-1,2,strip));
        rejected(()->raw.unpackRows(1,Integer.MAX_VALUE,strip));
        rejected(()->raw.unpackRows(0,1,ByteBuffer.allocate(w*2-1)));
        ByteArrayOutputStream original=new ByteArrayOutputStream();
        raw.original(new WritableByteChannel(){
            public boolean isOpen(){return true;}
            public void close(){throw new AssertionError("caller owns channel");}
            public int write(ByteBuffer src){
                int n=Math.min(37,src.remaining());
                for(int i=0;i<n;i++)original.write(src.get()&255);
                return n;
            }
        });
        check(Arrays.equals(original.toByteArray(),packed),"padding or partial writes");
        ByteBuffer batch=ByteBuffer.allocateDirect(row*7+2);
        batch.limit(2);batch.position(1);batch.mark();
        ByteBuffer copy=ByteBuffer.allocate(packed.length);
        int[] calls={0};
        raw.original(new WritableByteChannel(){
            public boolean isOpen(){return true;}
            public void close(){throw new AssertionError("caller owns channel");}
            public int write(ByteBuffer src){
                calls[0]++;
                int n=src.remaining();
                copy.put(src);
                return n;
            }
        },batch);
        check(calls[0]==(pad==0?1:(h+6)/7),"batched original writes");
        check(Arrays.equals(copy.array(),packed),"batched original pixels");
        check(batch.position()==1&&batch.limit()==2,"batch state");batch.reset();
        in.reset();
        check(in.position()==start&&in.limit()==end&&in.order()==ByteOrder.BIG_ENDIAN,"source modified");
        ByteBuffer shortRow=in.duplicate();
        shortRow.limit(end-1);
        rejected(()->new PackedBayer(shortRow,w,h,stride,bits));
        rejected(()->new PackedBayer(in,w,h,row-1,bits));
    }
    private static void roundTrip(int bits,int w,int h,int pad)throws IOException{
        // Construct the stream from high-byte groups and a separate low-bit field.
        Random r=new Random(2073L+bits+pad);
        int[] codes=new int[w*h];
        int mask=(1<<bits)-1;
        for(int i=0;i<codes.length;i++)codes[i]=i<=mask?i:r.nextInt(mask+1);
        ByteArrayOutputStream p=new ByteArrayOutputStream();
        if(bits==16){
            for(int c:codes){p.write(c);p.write(c>>8);}
        }else{
            int low=bits-8,group=8/low;
            for(int i=0;i<codes.length;i+=group){
                int lo=0;
                for(int j=0;j<group;j++){
                    p.write(codes[i+j]>>low);
                    lo|=(codes[i+j]&((1<<low)-1))<<(low*j);
                }
                p.write(lo);
            }
        }
        verify(bits,w,h,p.toByteArray(),pad,codes);
    }
    public static void main(String[] args)throws IOException{
        verify(10,4,2,new byte[]{0,1,2,3,(byte)0xe4, -1,-2,-3,-4,0x1b},13,
               new int[]{0,5,10,15,1023,1018,1013,1008});
        verify(12,4,2,new byte[]{0,1,(byte)0xba,2,3,(byte)0xdc, -1,-2,(byte)0xef,-3,-4,(byte)0xcd},7,
               new int[]{10,27,44,61,4095,4078,4061,4044});
        for(int b:new int[]{10,12,16}){
            roundTrip(b,512,130,0);
            roundTrip(b,4032,18,47);
            roundTrip(b,4080,24,256);
            int max=(1<<b)-1;
            float[] black={63.75f,0,1,64.25f};
            PackedBayer.checkLevels(b,max,black);
            rejected(()->PackedBayer.checkLevels(b,max+1,black));
            rejected(()->PackedBayer.checkLevels(b,64,black));
            rejected(()->PackedBayer.checkLevels(b,max,null));
            rejected(()->PackedBayer.checkLevels(b,max,new float[]{0,0,0,Float.NaN}));
            rejected(()->PackedBayer.checkLevels(b,max,new float[]{0,0,0,-1}));
            rejected(()->PackedBayer.checkLevels(b,max,new float[]{0,0,0,max}));
            rejected(()->new PackedBayer(ByteBuffer.allocate(12),4,2,Integer.MAX_VALUE,b));
            rejected(()->new PackedBayer(ByteBuffer.allocate(12),Integer.MAX_VALUE-3,2,10,b));
        }
        ByteBuffer plane=ByteBuffer.allocate(128);
        rejected(()->new PackedBayer(plane,6,2,16,12));
        rejected(()->new PackedBayer(plane,4,3,16,10));
        rejected(()->new PackedBayer(plane,4,2,16,8));
        rejected(()->new PackedBayer(plane,4,0,16,10));
        rejected(()->new PackedBayer(null,4,2,16,10));
        System.out.println("PackedBayer passed: RAW10/12/16 all codes, padded rows, truncation, original bytes, levels");
    }
}
