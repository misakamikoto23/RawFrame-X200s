package lab.x200s.raw;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.text.SimpleDateFormat;
import java.util.BitSet;
import java.util.Date;
import java.util.Locale;

/** Uncompressed, scene-linear RGB DNG. Each worker supplies complete output
 * rows in little-endian RGB16 order. No full-image Java allocation is needed.
 * The sensor black levels, WB, demosaic and camera matrix are already applied. */
final class ShiftDng implements AutoCloseable {
    static final int HEADER=4096;
    private final File pending,target;
    private final FileChannel channel;
    private final int height,stride;
    private final long length;
    private final BitSet claimed;
    private int completed;
    private boolean failed,published,closed;

    ShiftDng(File directory,String fileName,int width,int height,int orientation,String lensId,
             int frames,boolean hdr,long wallMillis,long exposureNs,int iso)throws IOException{
        this(directory,fileName,width,height,orientation,lensId,frames,hdr,wallMillis,exposureNs,iso,null,null);
    }

    ShiftDng(File directory,String fileName,int width,int height,int orientation,String lensId,
             int frames,boolean hdr,long wallMillis,long exposureNs,int iso,String make,String model)throws IOException{
        this(directory,fileName,width,height,orientation,lensId,frames,hdr,wallMillis,exposureNs,iso,make,model,3);
    }
    ShiftDng(File directory,String fileName,int width,int height,int orientation,String lensId,
             int frames,boolean hdr,long wallMillis,long exposureNs,int iso,String make,String model,int baseline)throws IOException{
        if(baseline<3||baseline>5)throw new IOException("DNG 线性标度无效");
        if(directory==null||!directory.isDirectory()||fileName==null||fileName.isEmpty()||
                fileName.equals(".")||fileName.equals("..")||fileName.indexOf('/')>=0||
                fileName.indexOf('\\')>=0||fileName.indexOf(':')>=0||fileName.indexOf(0)>=0)
            throw new IOException("无效的 DNG 保存位置");
        if(width<1||height<1||width>65535||height>65535||orientation<1||orientation>8||
                frames<1||HEADER+6L*width*height>0xffffffffL)
            throw new IOException("无效的线性 DNG 参数");
        this.height=height;stride=6*width;length=HEADER+(long)stride*height;
        claimed=new BitSet(height);
        target=new File(directory,fileName);
        checkTarget();
        ByteBuffer header=new Header().encode(width,height,orientation,lensId,frames,hdr,wallMillis,exposureNs,iso,make,model,baseline);
        pending=File.createTempFile(".rf-linear-",".part",directory);
        FileChannel temp=null;
        try{
            temp=FileChannel.open(pending.toPath(),StandardOpenOption.WRITE);
            send(temp,header,0);
            channel=temp;
        }catch(IOException|RuntimeException e){
            if(temp!=null)try{temp.close();}catch(IOException x){e.addSuppressed(x);}
            try{Files.deleteIfExists(pending.toPath());}catch(IOException x){e.addSuppressed(x);}
            throw e;
        }
    }
    private void checkTarget()throws IOException{
        if(Files.exists(target.toPath(),LinkOption.NOFOLLOW_LINKS))
            throw new IOException("同名 DNG 已存在");
    }
    private static void send(FileChannel ch,ByteBuffer bytes,long at)throws IOException{
        while(bytes.hasRemaining()){
            int n=ch.write(bytes,at);
            if(n<=0)throw new IOException("线性 DNG 写入未完成");
            at+=n;
        }
    }
    private void ensureOpen()throws IOException{
        if(failed||closed||!channel.isOpen())throw new IOException("线性 DNG 已停止写入");
    }

    /** y and rows are output scan lines, independent of the input Bayer rows.
     * Never share a file cursor or change the caller's buffer state. */
    void write(int y,int rows,ByteBuffer data)throws IOException{
        if(y<0||rows<1||rows>height||y>height-rows||data==null||!data.isDirect()||
                data.position()!=0||data.remaining()<(long)rows*stride)
            throw new IOException("线性 DNG 行号或缓冲区异常");
        ByteBuffer block=data.duplicate();
        block.limit(rows*stride);
        synchronized(this){
            ensureOpen();
            int next=claimed.nextSetBit(y);
            if(next>=0&&next<y+rows)throw new IOException("线性 DNG 行重复");
            claimed.set(y,y+rows);
        }
        boolean ok=false;
        try{
            send(channel,block,HEADER+(long)y*stride);
            ok=true;
        }finally{
            synchronized(this){if(ok)completed+=rows;else failed=true;}
        }
    }
    /** Call after joining all workers. A trailing stripe can extend the file
     * to its final length while earlier stripes are still missing. */
    synchronized File finish()throws IOException{
        if(published)return target;
        ensureOpen();
        if(completed!=height||claimed.cardinality()!=height||channel.size()!=length)
            throw new IOException("线性 DNG 未写满 "+completed+" / "+height+" 行");
        channel.force(true);
        channel.close();
        // Same-directory atomic publication. Serialize competing app writers
        // and fail rather than replacing a previous capture or copying in place.
        synchronized(ShiftDng.class){
            checkTarget();
            Files.move(pending.toPath(),target.toPath(),StandardCopyOption.ATOMIC_MOVE);
            published=true;
        }
        return target;
    }
    @Override public synchronized void close()throws IOException{
        if(closed)return;
        closed=true;
        try{channel.close();}
        finally{if(!published)Files.deleteIfExists(pending.toPath());}
    }

    /** Classic TIFF with one contiguous RGB strip, raw IFD 0 and EXIF sub-IFD.
     * ColorMatrix1 is XYZ D65 -> linear Rec.709. ForwardMatrix1 is linear
     * Rec.709 -> XYZ D50, Bradford-adapted to xy (0.3457, 0.3585).
     * See Adobe DNG 1.7.1, chapters 4 to 6. Matrices are stored row-major. */
    private static final class Header {
        private static final int EXIF=1024,VALUES=1536;
        private final ByteBuffer file=little(HEADER);
        private int base,count,last,tail=VALUES;
        private static ByteBuffer little(int bytes){
            return ByteBuffer.allocate(bytes).order(ByteOrder.LITTLE_ENDIAN);
        }
        private void begin(int offset){
            base=offset;last=0;count=0;file.position(offset+2);
        }
        private void end(){file.putShort(base,(short)count);file.putInt(0);}
        private void tag(int id,int type,int n,byte[] bytes)throws IOException{
            if(id<=last||file.position()+16>(base==8?EXIF:VALUES)||tail+bytes.length>HEADER)
                throw new IOException("DNG 标签布局异常");
            last=id;count++;
            file.putShort((short)id).putShort((short)type).putInt(n);
            if(bytes.length<=4){
                file.put(bytes);file.position(file.position()+4-bytes.length);
            }else{
                file.putInt(tail);
                System.arraycopy(bytes,0,file.array(),tail,bytes.length);
                tail=(tail+bytes.length+3)&~3;
            }
        }
        private void text(int id,String value)throws IOException{
            byte[] bytes=(value+"\0").getBytes(StandardCharsets.US_ASCII);
            tag(id,2,bytes.length,bytes);
        }
        private void shorts(int id,int... values)throws IOException{
            ByteBuffer b=little(2*values.length);
            for(int v:values)b.putShort((short)v);
            tag(id,3,values.length,b.array());
        }
        private void longs(int id,int... values)throws IOException{
            ByteBuffer b=little(4*values.length);
            for(int v:values)b.putInt(v);
            tag(id,4,values.length,b.array());
        }
        private void fractions(int id,boolean signed,int divisor,int... numerators)throws IOException{
            ByteBuffer b=little(8*numerators.length);
            for(int v:numerators)b.putInt(v).putInt(divisor);
            tag(id,signed?10:5,numerators.length,b.array());
        }
        private void exposure(long ns)throws IOException{
            if(ns<=0)return;
            long a=ns,b=1_000_000_000L;
            while(b!=0){long r=a%b;a=b;b=r;}
            long numerator=ns/a;
            int denominator=(int)(1_000_000_000L/a);
            while(numerator>0xffffffffL&&denominator%10==0){
                numerator=(numerator+5)/10;denominator/=10;
            }
            if(numerator<=0xffffffffL)fractions(33434,false,denominator,(int)numerator);
        }
        private static String cameraText(String s){
            if(s==null||s.trim().isEmpty())return "Unknown";
            String ascii=s.trim().replaceAll("[^ -~]","?");
            return ascii.substring(0,Math.min(48,ascii.length()));
        }
        ByteBuffer encode(int w,int h,int orientation,String lensId,int frames,boolean hdr,
                          long wallMillis,long exposureNs,int iso,String make,String model,int baseline)throws IOException{
            String time=new SimpleDateFormat("yyyy:MM:dd HH:mm:ss",Locale.US).format(new Date(wallMillis));
            String lens="3".equals(lensId)?"Tele":"Main";
            boolean portable=make!=null||model!=null,portableShift=portable&&frames>3;
            make=portable?cameraText(make):"vivo";
            model=portable?cameraText(model):"X200s";
            file.put((byte)'I').put((byte)'I').putShort((short)42).putInt(8);
            begin(8);
            longs(254,0);longs(256,w);longs(257,h);
            shorts(258,16,16,16);shorts(259,1);shorts(262,34892); // LinearRaw
            text(270,"RawFrame "+(hdr?"HDR ":"")+(portableShift?"Portable Shift":portable?"Portable":"Shift")+
                    ", "+frames+(portableShift?" registered":"")+" frames, linear Rec.709 D65, "+
                    (65536>>baseline)+" codes per unit, reference exposure in EXIF");
            text(271,make);text(272,model);
            longs(273,HEADER);shorts(274,orientation);shorts(277,3);
            longs(278,h);longs(279,(int)(6L*w*h));shorts(284,1);
            text(305,portableShift?"RawFrame Portable Shift":portable?"RawFrame Portable HDR":"RawFrame Shift");text(306,time);
            shorts(339,1,1,1);longs(34665,EXIF);
            tag(50706,1,4,new byte[]{1,4,0,0});tag(50707,1,4,new byte[]{1,2,0,0});
            text(50708,make+" "+model+" RawFrame "+(portable?"Portable":lens)+" Linear 709");
            shorts(50713,1,1);shorts(50714,0,0,0);longs(50717,65535,65535,65535);
            fractions(50718,false,1,1,1);longs(50719,0,0);longs(50720,w,h);
            fractions(50721,true,10000000,32409699,-15373832,-4986108,
                    -9692436,18759675,415551,556301,-2039770,10569715);
            fractions(50728,false,1,1,1,1);
            // Preserve three to five stops above scene 1.0. BaselineExposure is a
            // rendering hint, never a rescale or a clamp of the stored samples.
            fractions(50730,true,1,baseline);
            shorts(50778,21);longs(50829,0,0,h,w);
            fractions(50964,true,10000000,4360657,3851515,1430784,
                    2224932,7168870,606198,139239,970813,7140994);
            end();
            begin(EXIF);
            exposure(exposureNs);
            if(iso>0){
                shorts(34855,Math.min(65535,iso));
                shorts(34864,3);longs(34867,iso);
            }
            tag(36864,7,4,new byte[]{48,50,51,49});
            text(36867,time);text(36868,time);
            text(37521,String.format(Locale.US,"%03d",Math.floorMod(wallMillis,1000L)));
            shorts(40961,65535);longs(40962,w);longs(40963,h);
            if(!portable)text(42036,"vivo X200s "+lens);
            end();file.clear();return file;
        }
    }
}
