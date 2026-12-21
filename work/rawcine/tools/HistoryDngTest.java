package lab.x200s.raw;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;

/** Host fixtures use sparse files. Only the TIFF header contains data. */
public final class HistoryDngTest {
    private final ByteBuffer b=le(4096);
    private int tail=1536;
    private static ByteBuffer le(int size){return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN);}
    private void tag(int id,int type,int n,int v){
        b.putShort((short)id).putShort((short)type).putInt(n).putInt(v);
    }
    private void data(int id,int type,int n,byte[] bytes){
        tag(id,type,n,tail);
        System.arraycopy(bytes,0,b.array(),tail,bytes.length);
        tail=(tail+bytes.length+3)&~3;
    }
    private void text(int id,String s){
        byte[] bytes=(s+"\0").getBytes(StandardCharsets.US_ASCII);data(id,2,bytes.length,bytes);
    }
    static void stub(Path file,String reel,int kind)throws IOException{
        new HistoryDngTest().write(file,reel,kind);
    }
    private void write(Path file,String reel,int kind)throws IOException{
        boolean linear=kind==1,jpeg=kind==4;
        int w=linear?8192:4096,h=linear?6144:3072,bytes=linear?w*h*6:kind==3?w*h*5/4:w*h*2;
        b.putInt(0x002a4949).putInt(8).putShort((short)0);
        tag(256,4,1,w);tag(257,4,1,h);
        if(linear)data(258,3,3,new byte[]{16,0,16,0,16,0});
        else tag(258,3,1,kind==3||jpeg?10:16);
        tag(259,3,1,jpeg?7:1);tag(262,3,1,linear?34892:32803);
        if(!jpeg)tag(273,4,1,4096);
        tag(277,3,1,linear?3:1);
        if(!jpeg){tag(278,4,1,h);tag(279,4,1,bytes);}
        text(305,linear?"RawFrame Shift":kind==5?"RawFrame 1.9.0":kind==2?"RawFrame 1.0":"RawFrame 1.11.0");
        if(jpeg){
            tag(322,4,1,w);tag(323,4,1,256);
            ByteBuffer offsets=le(48),counts=le(48);
            bytes=0;
            for(int i=0;i<12;i++){offsets.putInt(4096+bytes);counts.putInt(1024+i);bytes+=1024+i;}
            data(324,4,12,offsets.array());data(325,4,12,counts.array());
        }
        tag(34665,4,1,1024);tag(50706,1,4,0x401);
        if(kind>=2){
            data(51043,1,8,new byte[8]);
            data(51044,10,1,le(8).putInt(30).putInt(1).array());
        }
        if(!linear)text(51081,reel);
        b.putShort(8,(short)((b.position()-10)/12));
        b.position(1024);b.putShort((short)1);tag(34855,3,1,100);b.clear();
        try(FileChannel ch=FileChannel.open(file,StandardOpenOption.CREATE_NEW,
                StandardOpenOption.SPARSE,StandardOpenOption.WRITE)){
            while(b.hasRemaining())ch.write(b);
            ch.write(ByteBuffer.wrap(new byte[1]),4096L+bytes-1);
        }
    }
    private static void require(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
    private static void damage(Path p,int at,int v)throws IOException{
        try(FileChannel ch=FileChannel.open(p,StandardOpenOption.WRITE)){
            ByteBuffer block=le(4);block.putInt(0,v);ch.write(block,at);
        }
    }
    public static void main(String[] args)throws Exception{
        Path dir=Files.createTempDirectory(Paths.get(args[0]),"dng-");
        String shot="SHIFT_20261221_123456_789_1x_16",movie="RF_20261221_123456_789";
        require(!HistoryDng.original(dir,shot),"directory");
        for(int k=0;k<6;k++){
            boolean shift=k==0||k==5,linear=k==1,cinema=!shift&&!linear;
            Path p=dir.resolve("stub"+k+".dng");
            stub(p,cinema?movie:shot,k);
            require(HistoryDng.original(p,shot)==shift,"original "+k);
            require(HistoryDng.linear(p)==linear,"linear "+k);
            require(HistoryDng.cinema(p,movie)==cinema,"cinema "+k);
            require(!HistoryDng.original(p,shot+"X")&&!HistoryDng.cinema(p,movie+"X"),"wrong reel");
            require(!HistoryDng.original(p,movie)&&!HistoryDng.cinema(p,shot),"wrong class");
            if(k==0){
                Path link=dir.resolve("link.dng");
                try{Files.createSymbolicLink(link,p.getFileName());}
                catch(IOException|UnsupportedOperationException ex){System.out.println("Symlink unavailable: "+ex);}
                if(Files.isSymbolicLink(link)){
                    require(!HistoryDng.original(link,shot),"symlink");
                    Files.delete(link);
                }
            }
            try(FileChannel ch=FileChannel.open(p,StandardOpenOption.WRITE)){
                ch.truncate(ch.size()-1);
            }
            require(!HistoryDng.original(p,shot)&&!HistoryDng.linear(p)&&!HistoryDng.cinema(p,movie),"short "+k);
            Files.delete(p);
        }
        // Damage magic, IFD, count, size, software offset, software text or reel tag.
        for(int at:new int[]{0,4,8,14,18,18+9*12,1536,10+12*12}){
            Path p=dir.resolve("bad.dng");stub(p,shot,0);
            damage(p,at,Integer.MAX_VALUE);
            require(!HistoryDng.original(p,shot),"bad header at "+at);
            Files.delete(p);
        }
        Path p=dir.resolve("bad-tile.dng");stub(p,movie,4);
        damage(p,1552+4,4096); // make the second tile overlap the first
        require(!HistoryDng.cinema(p,movie),"invalid JPEG tiles");
        Files.delete(p);Files.delete(dir);
        System.out.println("HistoryDng passed for SHIFT, legacy, linear and three CinemaDNG encodings");
    }
}
