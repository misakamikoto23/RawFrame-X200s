package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import java.util.Collections;
import static java.nio.file.StandardOpenOption.*;

/** Desktop-only ISO BMFF tests. Optional args: synthetic.mp4 copy.mp4 [payload.json].
 * The input is read-only and the optional output must not exist. */
final class LogMetadataTest {
    private static final String JSON="{\"curve\":\"RF-Log\",\"note\":\"灰片 · 色域\"}";
    private static final byte[] FTYP=box("ftyp",new byte[]{'i','s','o','m',0,0,0,0});
    private static final byte[] MOOV=box("moov",box("free",new byte[0]));
    private static final byte[] MDAT=box("mdat",new byte[]{1,2,3,4});
    private static final byte[] BASIC=join(FTYP,MDAT,MOOV);
    private static final byte[] ID=ByteBuffer.allocate(16).putLong(0xba425211b1b147bfL)
            .putLong(0x826cf60704e800f2L).array();
    private static byte[] utf(String s){return s.getBytes(StandardCharsets.UTF_8);}
    private static byte[] join(byte[]... a){
        int n=0;
        for(byte[] p:a)n+=p.length;
        ByteBuffer b=ByteBuffer.allocate(n);
        for(byte[] p:a)b.put(p);
        return b.array();
    }
    private static byte[] box(String type,byte[] body){
        return ByteBuffer.allocate(8+body.length).putInt(8+body.length).put(utf(type)).put(body).array();
    }
    private static byte[] big(String type,long size){
        return ByteBuffer.allocate(16).putInt(1).put(utf(type)).putLong(size).array();
    }
    private static byte[] tag(byte[] bytes){return box("uuid",join(ID,bytes));}
    private static void check(boolean b){if(!b)throw new AssertionError();}
    interface IO { void run() throws IOException; }
    private static void fail(IO f)throws IOException{
        try{f.run();throw new AssertionError("IOException expected");}
        catch(IOException expected){/* Invalid input must fail closed. */}
    }
    // Literal top-level bytes except for one virtual sparse hole inside mdat.
    // This tests >4 GiB addressing without creating a large physical file.
    static final class Memory extends FileChannel {
        final byte[] data;
        final long gap;
        long length,pos;
        int writes,failAfter=-1;
        boolean badReadback;
        Memory(byte[] prefix){this(prefix,0);}
        Memory(byte[] prefix,long hole){
            data=Arrays.copyOf(prefix,prefix.length+LogMetadata.MAX_BYTES+64);
            gap=hole;length=prefix.length+gap;
        }
        byte[] content(){return Arrays.copyOf(data,(int)(length-gap));}
        int at(long offset){return Math.toIntExact(offset<FTYP.length+16?offset:offset-gap);}
        public long position(){return pos;}
        public FileChannel position(long n){pos=n;return this;}
        public long size(){return length;}
        public FileChannel truncate(long n){length=Math.min(n,length);pos=Math.min(pos,n);return this;}
        public void force(boolean metadata){}
        public int read(ByteBuffer b,long offset){
            if(offset>=length)return -1;
            int n=(int)Math.min(Math.min(b.remaining(),length-offset),7);
            b.put(data,at(offset),n);
            if(writes>0&&badReadback)b.put(b.position()-1,(byte)0);
            return n;
        }
        public int write(ByteBuffer b,long offset)throws IOException{
            if(writes==failAfter)throw new IOException("Simulated full disk");
            int n=Math.min(b.remaining(),11);
            b.get(data,at(offset),n);length=Math.max(length,offset+n);writes++;return n;
        }
        public int read(ByteBuffer b){throw new AssertionError();}
        public int write(ByteBuffer b){throw new AssertionError();}
        public long read(ByteBuffer[] b,int off,int len){throw new AssertionError();}
        public long write(ByteBuffer[] b,int off,int len){throw new AssertionError();}
        public long transferFrom(ReadableByteChannel s,long offset,long n){throw new AssertionError();}
        public long transferTo(long offset,long n,WritableByteChannel s){throw new AssertionError();}
        public MappedByteBuffer map(MapMode m,long off,long n){throw new AssertionError();}
        public FileLock tryLock(long off,long n,boolean shared){throw new AssertionError();}
        public FileLock lock(long off,long n,boolean shared){throw new AssertionError();}
        protected void implCloseChannel(){}
    }
    private static void roundtrip(Memory f,String value)throws IOException{
        final byte[] prefix=f.content();
        check(LogMetadata.read(f)==null);
        long at=f.size()-2;
        f.position(at);
        LogMetadata.append(f,value);
        check(value.equals(LogMetadata.read(f))&&f.position()==at);
        check(Arrays.equals(f.content(),join(prefix,tag(utf(value)))));
        int writes=f.writes;
        LogMetadata.append(f,value);
        fail(()->LogMetadata.append(f,"{}"));
        check(f.writes==writes&&f.position()==at);
    }
    private static void invalid(byte[] bytes)throws IOException{
        Memory f=new Memory(bytes);
        fail(()->LogMetadata.read(f));
        fail(()->LogMetadata.append(f,JSON));
        check(f.writes==0&&Arrays.equals(bytes,f.content()));
    }
    private static void synthetic(Path src,Path dst,String payload)throws IOException{
        Files.copy(src,dst);
        try(FileChannel in=FileChannel.open(dst,READ);FileChannel out=FileChannel.open(dst,WRITE)){
            in.position(5);out.position(3);
            check(LogMetadata.read(in)==null);
            LogMetadata.append(in,out,payload);
            check(payload.equals(LogMetadata.read(in)));
            check(in.position()==5&&out.position()==3);
            long length=out.size();
            LogMetadata.append(in,out,payload);
            check(out.size()==length&&length==Files.size(src)+24+utf(payload).length);
            System.out.println("Synthetic MP4, separate read/write channels, UUID bytes added: "+
                    (length-Files.size(src)));
        }
    }
    public static void main(String[] args)throws IOException{
        roundtrip(new Memory(BASIC),JSON);
        byte[] fake=tag(utf("hidden"));
        roundtrip(new Memory(join(FTYP,MOOV,box("mdat",fake),box("uuid",new byte[22]))),JSON);
        roundtrip(new Memory(join(FTYP,MOOV,box("free",fake),MDAT)),
                String.join("",Collections.nCopies(LogMetadata.MAX_BYTES/2,"é")));
        long hole=5L<<30;
        roundtrip(new Memory(join(FTYP,big("mdat",hole+16),MOOV),hole),JSON);
        long huge=0xffffffffL;
        roundtrip(new Memory(join(FTYP,ByteBuffer.allocate(16).putInt(-1).put(utf("mdat")).array(),
            MOOV),huge-16),JSON);
        Memory extended=new Memory(join(BASIC,big("uuid",32+utf(JSON).length),ID,utf(JSON)));
        check(JSON.equals(LogMetadata.read(extended)));
        Memory openEnded=new Memory(join(FTYP,MOOV,new byte[4],utf("mdat"),fake));
        check(LogMetadata.read(openEnded)==null);
        fail(()->LogMetadata.append(openEnded,JSON));
        check(openEnded.writes==0);
        for(byte[] malformed:new byte[][]{
            new byte[5],new byte[]{0,0,0,7,'f','r','e','e'},Arrays.copyOf(big("free",80),12),
            big("free",-1),big("free",8),big("free",Long.MAX_VALUE),box("uuid",new byte[15]),
            tag(new byte[0]),tag(new byte[]{(byte)0xff}),tag(new byte[LogMetadata.MAX_BYTES+1]),
            join(fake,fake),Arrays.copyOf(fake,fake.length-1)
        })invalid(join(BASIC,malformed));
        Memory m=new Memory(BASIC);
        fail(()->LogMetadata.append(new Memory(join(FTYP,MDAT)),JSON));
        fail(()->LogMetadata.append(m,null));fail(()->LogMetadata.append(m,""));
        fail(()->LogMetadata.append(m,"\ud800"));
        fail(()->LogMetadata.append(m,String.join("",Collections.nCopies(6000,"字"))));
        check(m.writes==0);
        m.position(4000);m.failAfter=2;
        fail(()->LogMetadata.append(m,JSON));
        check(m.writes==2&&m.position()==4000&&Arrays.equals(BASIC,m.content()));
        Memory mismatch=new Memory(BASIC);mismatch.badReadback=true;
        fail(()->LogMetadata.append(mismatch,JSON));
        check(Arrays.equals(mismatch.content(),BASIC));
        System.out.println("ISO BMFF tests passed: strict UTF-8, byte limit, duplicate/idempotent tags,"+
            " nested imitation, 32/64-bit and EOF boxes, truncation, short I/O and rollback.");
        if(args.length>0){
            if(args.length<2||args.length>3)throw new IllegalArgumentException("input.mp4 copy.mp4 [payload.json]");
            synthetic(Paths.get(args[0]),Paths.get(args[1]),args.length==3?
                new String(Files.readAllBytes(Paths.get(args[2])),StandardCharsets.UTF_8):JSON);
        }
    }
}
