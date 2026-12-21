package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.channels.WritableByteChannel;

/** One Camera2 RAW plane. Preserve the caller's position, limit, mark and byte order. */
final class PackedBayer {
    final int width,height,stride,bits,rowBytes;
    private final ByteBuffer data;

    PackedBayer(ByteBuffer source,int width,int height,int stride,int bits)throws IOException{
        if(source==null||width<1||height<1||stride<1||bits!=10&&bits!=12&&bits!=16)
            throw new IOException("RAW 布局参数无效");
        // Both Android packed formats specify four-pixel widths and even heights.
        if(bits!=16&&((width&3)!=0||(height&1)!=0))
            throw new IOException("RAW"+bits+" 尺寸不符合打包规范");
        long row=(long)width*bits/8;
        // The last row may omit its trailing padding.
        if(row>stride||(long)(height-1)*stride+row>source.remaining())
            throw new IOException("RAW 数据截断或行跨度过小");
        this.width=width;this.height=height;this.stride=stride;this.bits=bits;
        rowBytes=(int)row;
        data=source.slice();
    }

    static void checkLevels(int bits,int white,float[] black)throws IOException{
        if((bits!=10&&bits!=12&&bits!=16)||white<=0||white>((1<<bits)-1)||black==null||black.length!=4)
            throw new IOException("RAW 白电平与数据格式不匹配，或缺少黑电平");
        for(float level:black)if(!(level>=0&&level<white))
            throw new IOException("RAW 黑电平无效");
    }

    private ByteBuffer row(int y){
        int start=y*stride;
        data.limit(start+rowBytes);
        data.position(start);
        return data;
    }

    /** Copy exactly the reported number of pixels, without padding or rescaling codes. */
    void original(WritableByteChannel out)throws IOException{
        for(int y=0;y<height;y++){
            ByteBuffer b=row(y);
            while(b.hasRemaining())if(out.write(b)<=0)throw new IOException("RAW 原始数据写入中断");
        }
    }

    /** Output is contiguous, unscaled 16-bit little-endian sensor samples for DngCreator. */
    ByteBuffer unpack()throws IOException{
        long bytes=2L*width*height;
        if(bytes>Integer.MAX_VALUE)throw new IOException("RAW 数据超过 DNG 缓冲区上限");
        ByteBuffer out=ByteBuffer.allocateDirect((int)bytes).order(ByteOrder.LITTLE_ENDIAN);
        unpackTo(out);
        return out;
    }

    /** Write at the caller's position without changing the buffer state. Supports a
     * reusable video buffer or a mapped temporary plane for multi-frame capture. */
    void unpackTo(ByteBuffer destination)throws IOException{
        if(destination==null||destination.isReadOnly()||destination.remaining()<2L*width*height)
            throw new IOException("RAW 解包缓冲区无效");
        ByteBuffer out=destination.slice().order(ByteOrder.LITTLE_ENDIAN);
        if(bits==16){
            for(int y=0;y<height;y++)out.put(row(y));
            return;
        }
        // Bulk transfers keep the inner loop off direct-buffer JNI and bounds checks.
        ShortBuffer words=out.asShortBuffer();
        byte[] src=new byte[rowBytes];
        short[] dst=new short[width];
        for(int y=0;y<height;y++){
            row(y).get(src);
            if(bits==10){
                for(int i=0,j=0;i<rowBytes;i+=5,j+=4){
                    int lo=src[i+4]&255;
                    dst[j]=(short)(((src[i]&255)<<2)|(lo&3));
                    dst[j+1]=(short)(((src[i+1]&255)<<2)|((lo>>2)&3));
                    dst[j+2]=(short)(((src[i+2]&255)<<2)|((lo>>4)&3));
                    dst[j+3]=(short)(((src[i+3]&255)<<2)|(lo>>6));
                }
            }else{
                for(int i=0,j=0;i<rowBytes;i+=3,j+=2){
                    int lo=src[i+2]&255;
                    dst[j]=(short)(((src[i]&255)<<4)|(lo&15));
                    dst[j+1]=(short)(((src[i+1]&255)<<4)|(lo>>4));
                }
            }
            words.put(dst);
        }
    }
}
