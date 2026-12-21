package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * A private ISO BMFF top-level uuid box. Network order size, 'uuid', 16-byte
 * user type, then exactly the UTF-8 JSON bytes. The JSON schema belongs to
 * the caller. This does not alter colr, the HEVC VUI or any sample offsets.
 *
 * Use only on seekable files. The caller owns the channels and must have
 * exclusive access after stopping/releasing its muxer and before publication.
 * No channel cursor is used for the positional I/O.
 */
final class LogMetadata {
    static final UUID USER_TYPE=UUID.fromString("ba425211-b1b1-47bf-826c-f60704e800f2");
    static final int MAX_BYTES=16384;
    private static final int UUID_BOX=0x75756964,FTYP=0x66747970,MOOV=0x6d6f6f76,MDAT=0x6d646174;
    private static final int HEADER=24,MAX_BOXES=2048;

    private LogMetadata(){}

    private static void readAt(FileChannel in,ByteBuffer buf,long offset,int count)throws IOException{
        buf.clear();
        buf.limit(count);
        while(buf.hasRemaining()){
            int n=in.read(buf,offset);
            if(n<=0)throw new IOException("MP4 元数据读取不完整");
            offset+=n;
        }
        buf.flip();
    }

    private static String payload(FileChannel in,long offset,long length)throws IOException{
        if(length<1||length>MAX_BYTES)throw new IOException("Log 元数据长度无效");
        ByteBuffer buf=ByteBuffer.allocate((int)length);
        readAt(in,buf,offset,(int)length);
        return StandardCharsets.UTF_8.newDecoder().decode(buf).toString();
    }

    // Seek over media (including 64-bit mdat) by its declared size. Looking for
    // a trailing magic string alone could accept an imitation inside mdat.
    private static String scan(FileChannel in,long length,boolean writing)throws IOException{
        ByteBuffer b=ByteBuffer.allocate(16);
        String found=null;
        boolean ftyp=false,moov=false,mdat=false;
        int boxes=0;
        for(long start=0;start<length;){
            if(++boxes>MAX_BOXES)throw new IOException("MP4 顶层盒数量超过限制");
            long remaining=length-start;
            if(remaining<8)throw new IOException("MP4 顶层盒头截断");
            readAt(in,b,start,8);
            long size=b.getInt()&0xffffffffL;
            int type=b.getInt(),header=8;
            if(size==1){
                if(remaining<16)throw new IOException("MP4 扩展盒头截断");
                readAt(in,b,start+8,8);
                size=b.getLong();
                header=16;
            }else if(size==0){
                // Size zero consumes all remaining bytes, even future appends.
                if(writing)throw new IOException("MP4 尾盒延伸至文件结束，未追加元数据");
                size=remaining;
            }
            if(size<header||size>remaining)throw new IOException("MP4 顶层盒越界");
            if(type==UUID_BOX){
                if(size<header+16)throw new IOException("MP4 UUID 盒头截断");
                readAt(in,b,start+header,16);
                if(b.getLong()==USER_TYPE.getMostSignificantBits()&&b.getLong()==USER_TYPE.getLeastSignificantBits()){
                    if(found!=null)throw new IOException("MP4 存在重复的 Log 元数据");
                    found=payload(in,start+header+16,size-header-16);
                }
            }else if(type==FTYP)ftyp=size>=header+8;
            else if(type==MOOV)moov=size>header;
            else if(type==MDAT)mdat=size>header;
            start+=size;
        }
        if(writing&&(!ftyp||!moov||!mdat))throw new IOException("MP4 未完成封装");
        if(writing&&found==null&&boxes>=MAX_BOXES)throw new IOException("没有可追加的顶层盒空间");
        return found;
    }

    /** Returns null if no top-level RawFrame box is present. */
    static String read(FileChannel in)throws IOException{
        try{return scan(in,in.size(),false);}
        catch(RuntimeException e){throw new IOException("无法读取 MP4 元数据",e);}
    }

    static void append(FileChannel file,String json)throws IOException{
        append(file,file,json);
    }

    /** The two streams can be separate read/write views of the same pending
     * MediaStore descriptor. Never use an append-only or truncating open mode. */
    static void append(FileChannel reader,FileChannel writer,String json)throws IOException{
        if(json==null||json.length()==0||json.length()>MAX_BYTES)
            throw new IOException("Log 元数据长度无效");
        ByteBuffer body=StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(json));
        if(body.remaining()>MAX_BYTES)throw new IOException("Log 元数据超过字节上限");
        int size=HEADER+body.remaining();
        ByteBuffer box=ByteBuffer.allocate(size);
        box.putInt(size).putInt(UUID_BOX).putLong(USER_TYPE.getMostSignificantBits())
            .putLong(USER_TYPE.getLeastSignificantBits()).put(body);
        box.flip();
        final long original,position;
        try{
            original=reader.size();
            String old=scan(reader,original,true);
            if(original>Long.MAX_VALUE-size||reader.size()!=original||writer.size()!=original)
                throw new IOException("MP4 长度不一致");
            if(old!=null){
                if(old.equals(json))return;
                throw new IOException("已有另一份 Log 元数据，未覆盖");
            }
            position=writer.position();
        }catch(RuntimeException e){throw new IOException("无法检查 MP4 通道",e);}
        try{
            while(box.hasRemaining()){
                if(writer.write(box,original+box.position())<=0)
                    throw new IOException("Log 元数据写入停滞");
            }
            writer.force(true);
            if(writer.size()!=original+size||reader.size()!=original+size)
                throw new IOException("Log 元数据写入长度异常");
            ByteBuffer check=ByteBuffer.allocate(size);
            readAt(reader,check,original,size);
            box.rewind();
            if(!box.equals(check))throw new IOException("Log 元数据回读不符");
        }catch(IOException|RuntimeException error){
            IOException failure=new IOException("MP4 元数据追加失败",error);
            try{
                // No original byte is overwritten. Undo only our own partial
                // tail, never truncate a concurrent writer's unrelated data.
                long length=writer.size();
                if(length!=original){
                    if(length<original||length>original+size)throw new IOException("文件长度已改变，不能回滚");
                    writer.truncate(original);
                    if(writer.position()!=position)writer.position(position);
                    writer.force(true);
                    if(writer.size()!=original)throw new IOException("未能复原 MP4 原始长度");
                }
            }catch(IOException|RuntimeException rollback){failure.addSuppressed(rollback);}
            throw failure;
        }
    }
}
