package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * RF-Log version 1 uses BT.2020 primaries, an unspecified transfer (the log
 * formula is private) and BT.2020 non-constant-luminance matrix, full range.
 * Some muxers replace the primaries with 'unspecified' in the MP4 container
 * even when the HEVC bitstream has the intended full 9/2/9 declaration.
 *
 * Only call on our own closed, unpublished, single-track movie after checking
 * the SPS. The channels must refer to that same seekable file, with exclusive
 * access and no append or truncating open mode. No byte offsets are changed.
 */
final class Mp4Color {
    private static final byte[] RF={0,9,0,2,0,9,(byte)0x80};
    private static final int VISUAL_HEADER=78,MAX_BOXES=2048;
    private final FileChannel reader;
    private final ByteBuffer buf=ByteBuffer.allocate(16);
    private int budget=MAX_BOXES;

    private Mp4Color(FileChannel reader){this.reader=reader;}
    private static final class Box {
        final int type;
        final long data,end;
        Box(int type,long data,long end){this.type=type;this.data=data;this.end=end;}
        long size(){return end-data;}
    }
    private static int code(String type){
        return type.charAt(0)<<24 | type.charAt(1)<<16 | type.charAt(2)<<8 | type.charAt(3);
    }
    private static void require(boolean ok,String error)throws IOException{
        if(!ok)throw new IOException(error);
    }
    private ByteBuffer read(long at,int n)throws IOException{
        buf.clear();
        buf.limit(n);
        while(buf.hasRemaining()){
            int got=reader.read(buf,at);
            require(got>0,"MP4 盒读取不完整");
            at+=got;
        }
        buf.flip();
        return buf;
    }
    private List<Box> children(Box parent,int skip)throws IOException{
        require(parent.size()>=skip,"MP4 父盒被截断");
        ArrayList<Box> entries=new ArrayList<>();
        for(long at=parent.data+skip;at<parent.end;){
            long left=parent.end-at;
            require(--budget>=0&&left>=8,"MP4 盒过多或盒头截断");
            ByteBuffer b=read(at,8);
            long length=b.getInt()&0xffffffffL;
            int type=b.getInt(),header=8;
            if(length==1){
                require(left>=16,"MP4 扩展盒头截断");
                length=read(at+8,8).getLong();
                header=16;
            }
            // Never guess boundaries for an unfinished size=0 box.
            require(length>=header&&length<=left,"MP4 盒长度无效");
            entries.add(new Box(type,at+header,at+length));
            at+=length;
        }
        return entries;
    }
    private static Box one(List<Box> entries,String type)throws IOException{
        int key=code(type);
        Box selected=null;
        for(Box item:entries)if(item.type==key){
            require(selected==null,"MP4 重复盒 "+type);
            selected=item;
        }
        if(selected==null&&!type.equals("colr"))throw new IOException("MP4 缺少盒 "+type);
        return selected;
    }
    private long locate(long size)throws IOException{
        // Navigate box boundaries, never match byte signatures in mdat or hvcC.
        List<Box> top=children(new Box(0,0,size),0);
        require(one(top,"ftyp").size()>=8&&one(top,"mdat").size()>0,"MP4 数据未就绪");
        Box track=one(children(one(top,"moov"),0),"trak");
        Box media=one(children(track,0),"mdia");
        List<Box> mdia=children(media,0);
        Box handler=one(mdia,"hdlr");
        require(handler.size()>=12&&read(handler.data+8,4).getInt()==code("vide"),"需要单视频轨 MP4");
        Box stbl=one(children(one(mdia,"minf"),0),"stbl");
        Box stsd=one(children(stbl,0),"stsd");
        require(stsd.size()>=8,"MP4 样本描述截断");
        ByteBuffer count=read(stsd.data,8);
        require(count.getInt()==0&&count.getInt()==1,"需要单个 MP4 样本描述");
        List<Box> entries=children(stsd,8);
        require(entries.size()==1,"MP4 样本描述数量不符");
        Box entry=entries.get(0);
        if(entry.type!=code("hvc1")&&entry.type!=code("hev1"))return -1;
        List<Box> extensions=children(entry,VISUAL_HEADER);
        Box color=one(extensions,"colr");
        if(color==null)return -1;
        require(color.size()>=4,"MP4 colr 截断");
        if(read(color.data,4).getInt()!=code("nclx"))return -1;
        require(color.size()==11,"MP4 nclx 长度异常");
        Box hevc=one(extensions,"hvcC");
        require(hevc.size()>=23&&read(hevc.data,1).get()==1,"MP4 HEVC 配置无效");
        return color.data+4;
    }
    private byte[] fields(long at)throws IOException{
        byte[] out=new byte[RF.length];
        read(at,out.length).get(out);
        return out;
    }
    private void store(FileChannel writer,long at,byte[] values,long length)throws IOException{
        ByteBuffer src=ByteBuffer.wrap(values);
        while(src.hasRemaining()){
            require(writer.write(src,at+src.position())>0,"MP4 nclx 写入停滞");
        }
        writer.force(true);
        require(writer.size()==length&&reader.size()==length,"MP4 nclx 文件长度变化");
        require(Arrays.equals(fields(at),values),"MP4 nclx 回读不符");
    }
    private boolean apply(FileChannel writer)throws IOException{
        long length=reader.size(),at=locate(length);
        if(at<0)return false;
        byte[] before=fields(at);
        require((before[6]&127)==0,"MP4 nclx 保留位异常");
        if(Arrays.equals(before,RF))return true;
        require(writer.size()==length&&reader.size()==length,"MP4 通道长度不一致");
        try{
            store(writer,at,RF,length);
        }catch(IOException|RuntimeException error){
            IOException failure=new IOException("MP4 nclx 校正失败",error);
            try{
                long end=writer.size();
                require(end>=length&&end-length<=RF.length,"MP4 文件长度异常，无法复原");
                // An O_APPEND descriptor may ignore the positional write.
                if(end>length){
                    writer.truncate(length);writer.force(true);
                    require(Arrays.equals(fields(at),before),"MP4 nclx 原字段核对失败");
                }else{
                    // Also restore on read failure. Do not depend on the failed
                    // reader to decide whether a partial write changed anything.
                    store(writer,at,before,length);
                }
            }catch(IOException|RuntimeException rollback){failure.addSuppressed(rollback);}
            throw failure;
        }
        return true;
    }

    /** Returns false when there is no applicable nclx field. Does not add
     * a missing colr box, touch the HEVC data, or change channel positions. */
    static boolean ensureRfLog(FileChannel reader,FileChannel writer)throws IOException{
        try{return new Mp4Color(reader).apply(writer);}
        catch(RuntimeException e){throw new IOException("无法访问 MP4 颜色信息",e);}
    }
}
