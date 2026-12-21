package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import static java.nio.file.StandardOpenOption.*;

/** Desktop-only tests. Optional CLI: Mp4ColorTest synthetic-input.mp4 new-copy.mp4
 * Never apply to arbitrary movies. The CLI assumes RF-Log SPS already verified. */
final class Mp4ColorTest {
    private static byte[] tag(String s){return s.getBytes(StandardCharsets.US_ASCII);}
    private static byte[] join(byte[]... data){
        int length=0;
        for(byte[] item:data)length+=item.length;
        ByteBuffer b=ByteBuffer.allocate(length);
        for(byte[] item:data)b.put(item);
        return b.array();
    }
    private static byte[] box(String name,byte[]... payload){
        byte[] data=join(payload);
        return ByteBuffer.allocate(8+data.length).putInt(8+data.length).put(tag(name)).put(data).array();
    }
    private static byte[] extended(String name,long size){
        return ByteBuffer.allocate(16).putInt(1).put(tag(name)).putLong(size).array();
    }
    private static final byte[] INITIAL={0,2,0,2,0,9,(byte)128};
    private static final byte[] TARGET={0,9,0,2,0,9,(byte)128};
    private static final byte[] FIRST=box("colr",tag("nclx"),INITIAL);
    private static final byte[] FINAL=box("colr",tag("nclx"),TARGET);
    private static final byte[] FTYP=box("ftyp",tag("isom"),new byte[4]);
    private static final byte[] MDAT=box("mdat",FIRST,FINAL);
    private static final byte[] HVCC=box("hvcC",new byte[]{1},new byte[22],FIRST);
    private static byte[] entry(String name,byte[]... extras){
        return box(name,new byte[78],HVCC,join(extras));
    }
    private static byte[] track(String handler,byte[]... entries){
        byte[] hdlr=box("hdlr",new byte[8],tag(handler),new byte[12]);
        byte[] stsd=box("stsd",new byte[7],new byte[]{(byte)entries.length},join(entries));
        return box("trak",box("mdia",hdlr,box("minf",box("stbl",stsd))));
    }
    private static byte[] movie(String name,byte[]... extras){
        return join(FTYP,MDAT,box("moov",track("vide",entry(name,extras))));
    }
    private static void check(boolean a){if(!a)throw new AssertionError();}
    private interface IO {void run()throws IOException;}
    private static void fail(IO operation)throws IOException{
        try{operation.run();throw new AssertionError("Expected IOException");}
        catch(IOException expected){check(expected.getSuppressed().length==0);}
    }

    /** Tiny virtual movie with an optional 5 GiB gap in its leading mdat. */
    private static final class Memory extends FileChannel {
        final byte[] data;
        final long gap;
        int writes,failOn=-1;
        long position=3;
        boolean failRead,failForce;
        Memory(byte[] movie){this(movie,0);}
        Memory(byte[] movie,long gap){this.data=movie.clone();this.gap=gap;}
        private int index(long pos){return Math.toIntExact(pos<FTYP.length+16?pos:pos-gap);}
        public int read(ByteBuffer dst,long pos)throws IOException{
            if(failRead&&writes>0){failRead=false;throw new IOException("read back");}
            int n=Math.min(dst.remaining(),3);
            dst.put(data,index(pos),n);return n;
        }
        public int write(ByteBuffer src,long pos)throws IOException{
            if(writes++==failOn)throw new IOException("partial write");
            int n=Math.min(src.remaining(),3);
            src.get(data,index(pos),n);return n;
        }
        public void force(boolean meta)throws IOException{
            if(failForce){failForce=false;throw new IOException("force");}
        }
        public long size(){return data.length+gap;}
        public long position(){return position;}
        public FileChannel position(long p){position=p;return this;}
        public FileChannel truncate(long length){throw new AssertionError();}
        public int read(ByteBuffer b){throw new AssertionError();}
        public int write(ByteBuffer b){throw new AssertionError();}
        public long read(ByteBuffer[] b,int off,int len){throw new AssertionError();}
        public long write(ByteBuffer[] b,int off,int len){throw new AssertionError();}
        public long transferFrom(ReadableByteChannel s,long off,long n){throw new AssertionError();}
        public long transferTo(long off,long n,WritableByteChannel s){throw new AssertionError();}
        public MappedByteBuffer map(MapMode m,long off,long n){throw new AssertionError();}
        public FileLock tryLock(long off,long n,boolean shared){throw new AssertionError();}
        public FileLock lock(long off,long n,boolean shared){throw new AssertionError();}
        protected void implCloseChannel(){}
    }
    private static void verify(byte[] initial,byte[] result,long gap)throws IOException{
        Memory f=new Memory(initial,gap);
        check(Mp4Color.ensureRfLog(f,f));
        check(f.position()==3&&Arrays.equals(result,f.data));
        int writes=f.writes;
        check(Mp4Color.ensureRfLog(f,f)&&writes==f.writes);
    }
    private static void absent(byte[] data)throws IOException{
        Memory f=new Memory(data);
        check(!Mp4Color.ensureRfLog(f,f)&&f.writes==0);
    }
    private static void invalid(byte[] data)throws IOException{
        Memory f=new Memory(data);
        fail(()->Mp4Color.ensureRfLog(f,f));
        check(f.writes==0);
    }
    private static void copy(Path src,Path dest)throws IOException{
        Files.copy(src,dest);
        try(FileChannel in=FileChannel.open(dest,READ);FileChannel out=FileChannel.open(dest,WRITE)){
            in.position(6);out.position(4);
            boolean found=Mp4Color.ensureRfLog(in,out);
            check(in.position()==6&&out.position()==4&&in.size()==Files.size(src));
            check(found==Mp4Color.ensureRfLog(in,out));
            System.out.println("Applicable nclx: "+found+", bytes: "+in.size());
        }
    }
    public static void main(String[] args)throws IOException{
        byte[] start=movie("hvc1",FIRST),end=movie("hvc1",FINAL);
        verify(start,end,0);
        verify(movie("hev1",box("colr",tag("nclx"),new byte[7])),movie("hev1",FINAL),0);
        verify(movie("hvc1",extended("colr",27),tag("nclx"),INITIAL),
               movie("hvc1",extended("colr",27),tag("nclx"),TARGET),0);
        long gap=5L<<30;
        byte[] lead=join(FTYP,extended("mdat",gap+16));
        verify(join(lead,box("moov",track("vide",entry("hev1",FIRST)))),
               join(lead,box("moov",track("vide",entry("hev1",FINAL)))),gap);
        Memory ready=new Memory(end);
        ready.failOn=0;
        check(Mp4Color.ensureRfLog(ready,ready)&&ready.writes==0);
        absent(movie("hvc1")); // mdat and hvcC still contain fake colr signatures.
        absent(movie("avc1",FIRST));
        absent(movie("hvc1",box("colr",tag("nclc"),new byte[6])));
        invalid(movie("hvc1",FIRST,FINAL));
        invalid(movie("hvc1",FIRST,HVCC));
        invalid(movie("hvc1",box("colr",tag("nclx"),new byte[6])));
        invalid(movie("hvc1",box("colr",tag("nclx"),new byte[8])));
        invalid(movie("hvc1",box("colr",tag("nclx"),new byte[6],new byte[]{1})));
        invalid(movie("hvc1",FIRST,new byte[5]));
        invalid(movie("hvc1",extended("colr",Long.MAX_VALUE)));
        invalid(movie("hvc1",extended("colr",-1)));
        invalid(movie("hvc1",new byte[4],tag("colr"),tag("nclx"),INITIAL));
        invalid(join(start,new byte[2]));
        invalid(Arrays.copyOf(start,start.length-1));
        byte[] e=entry("hvc1",FIRST);
        invalid(join(FTYP,MDAT,box("moov",track("soun",e))));
        invalid(join(FTYP,MDAT,box("moov",track("vide",e),track("soun",e))));
        invalid(join(FTYP,MDAT,box("moov",track("vide",e,e))));
        invalid(join(FTYP,MDAT,box("moov",track("vide",box("hvc1",new byte[77])))));
        for(int i=0;i<3;i++){
            Memory f=new Memory(start);
            if(i==0)f.failOn=1;
            if(i==1)f.failRead=true;
            if(i==2)f.failForce=true;
            fail(()->Mp4Color.ensureRfLog(f,f));
            check(f.writes>0&&f.position()==3&&Arrays.equals(f.data,start));
        }
        System.out.println("nclx checks passed: hvc1, hev1, no-op, absent, fake, 64-bit,"+
            " malformed, duplicate, partial write, readback and force rollback.");
        if(args.length!=0){
            if(args.length!=2)throw new IllegalArgumentException("input.mp4 new-copy.mp4");
            copy(Paths.get(args[0]),Paths.get(args[1]));
        }
    }
}
