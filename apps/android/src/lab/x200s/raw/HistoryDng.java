package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.regex.Pattern;

/** Match only the TIFF layouts written by CinemaDng and ShiftDng.
 * Reads the header and checks the payload extent without decoding pixels. */
final class HistoryDng {
    private static final int HEADER=4096,EXIF=1024,VALUES=1536,W=4096,H=3072;
    private static final int[] WIDTH={0,1,1,2,4,8,0,1,0,0,8};
    private static final Pattern SOFTWARE=Pattern.compile("RawFrame 1\\.[0-9]+(?:\\.[0-9]+)?");
    private final ByteBuffer b=ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN);
    private long length;

    static boolean original(Path file,String reel)throws IOException{
        return reel!=null&&reel.startsWith("SHIFT_")&&new HistoryDng().check(file,reel,false);
    }
    static boolean cinema(Path file,String reel)throws IOException{
        return reel!=null&&reel.startsWith("RF_")&&new HistoryDng().check(file,reel,true);
    }
    static boolean linear(Path file)throws IOException{
        return new HistoryDng().check(file,null,false);
    }
    // Same geometry alone cannot distinguish a 1x HDR result from a smaller camera's 2x stack.
    static boolean matchesLinear(Path file,int width,int height,int orientation,int baseline,int frames)throws IOException{
        HistoryDng image=new HistoryDng();
        if(!image.check(file,null,false))return false;
        if("RawFrame Portable HDR".equals(image.text(305))!=(frames==3))return false;
        int exposure=image.offset(50730,10,1);
        return image.scalar(256,4,width)&&image.scalar(257,4,height)&&image.scalar(274,3,orientation)
                &&exposure>=0&&image.b.getInt(exposure)==baseline&&image.b.getInt(exposure+4)==1;
    }
    private boolean check(Path file,String reel,boolean movie)throws IOException{
        if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))return false;
        try(FileChannel ch=FileChannel.open(file,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS)){
            length=ch.size();
            while(b.hasRemaining())if(ch.read(b)<=0)return false;
        }
        if(b.getInt(0)!=0x002a4949||b.getInt(4)!=8||!directory(8,EXIF)||!directory(EXIF,VALUES)
                ||!scalar(34665,4,EXIF)||!scalar(50706,1,4,0x401))return false;
        if(reel==null){
            int bits=offset(258,3,3);
            if(!scalar(262,3,34892)||!scalar(277,3,3)||bits<0||b.getInt(bits)!=0x00100010
                    ||b.getShort(bits+4)!=16)return false;
            if(file.getFileName().toString().startsWith("PORT_")){
                int x=offset(256,4,1),y=offset(257,4,1);
                if(x<0||y<0)return false;
                int w=b.getInt(x),h=b.getInt(y);
                boolean shift="RawFrame Portable Shift".equals(text(305));
                return (shift||"RawFrame Portable HDR".equals(text(305)))&&w>0&&h>0
                        &&((w|h)&(shift?3:1))==0&&(long)w*h<=(shift?104000000L:26000000L)
                        &&text(50708).endsWith(" Portable Linear 709")&&strip(h,6*w*h);
            }
            return scalar(256,4,2*W)&&scalar(257,4,2*H)&&"RawFrame Shift".equals(text(305))
                    &&strip(2*H,6*(2*W)*(2*H));
        }
        if(!scalar(256,4,W)||!scalar(257,4,H)||!scalar(262,3,32803)||!scalar(277,3,1)
                ||!reel.equals(text(51081))||!SOFTWARE.matcher(text(305)).matches())return false;
        // Versions 1.9 and 1.10 wrote movie timecode on stills too.
        if(movie&&(offset(51043,1,8)<0||offset(51044,10,1)<0))return false;
        if(scalar(258,3,16))return strip(H,2*W*H);
        if(!movie||!scalar(258,3,10))return false;
        if(scalar(259,3,1))return strip(H,W*H*5/4);
        int offsets=offset(324,4,12),counts=offset(325,4,12);
        if(!scalar(259,3,7)||!scalar(322,4,W)||!scalar(323,4,256)||offsets<0||counts<0)return false;
        int end=HEADER;
        for(int i=0;i<12;i++){
            int size=b.getInt(counts+4*i);
            if(size<=0||size>W*256*2+256||b.getInt(offsets+4*i)!=end)return false;
            end+=size;
        }
        return length==end;
    }
    private boolean strip(int rows,int bytes){
        return length==HEADER+bytes&&scalar(259,3,1)&&scalar(273,4,HEADER)
                &&scalar(278,4,rows)&&scalar(279,4,bytes);
    }
    // Validate all counts and offsets before dereferencing any external value.
    private boolean directory(int start,int limit){
        int end=start+2+12*(b.getShort(start)&65535),last=0;
        if(end+4>limit||end==start+2||b.getInt(end)!=0)return false;
        for(int i=start+2;i<end;i+=12){
            int tag=b.getShort(i)&65535,type=b.getShort(i+2)&65535,n=b.getInt(i+4);
            if(tag<=last||type>=WIDTH.length||WIDTH[type]==0||n<=0||n>HEADER)return false;
            int bytes=n*WIDTH[type],pos=b.getInt(i+8);
            if(bytes>4&&(pos<VALUES||pos>HEADER-bytes))return false;
            last=tag;
        }
        return true;
    }
    private int entry(int tag){
        for(int i=10,end=10+12*b.getShort(8);i<end;i+=12)
            if((b.getShort(i)&65535)==tag)return i;
        return -1;
    }
    private int offset(int tag,int type,int count){
        int i=entry(tag);
        if(i<0||b.getShort(i+2)!=type||b.getInt(i+4)!=count)return -1;
        return WIDTH[type]*count<=4?i+8:b.getInt(i+8);
    }
    private boolean scalar(int tag,int type,int value){return scalar(tag,type,1,value);}
    private boolean scalar(int tag,int type,int count,int value){
        int pos=offset(tag,type,count);
        return pos>=0&&b.getInt(pos)==value;
    }
    private String text(int tag){
        int i=entry(tag);
        if(i<0||b.getShort(i+2)!=2)return "";
        int bytes=b.getInt(i+4),pos=b.getInt(i+8);
        if(bytes<=4||bytes>160||b.get(pos+bytes-1)!=0)return "";
        return new String(b.array(),pos,bytes-1,StandardCharsets.US_ASCII);
    }
}
