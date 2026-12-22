package lab.x200s.raw;

import android.graphics.Rect;
import android.hardware.camera2.*;
import android.hardware.camera2.params.*;
import android.media.Image;
import android.os.Build;
import android.util.Rational;
import java.io.*;
import java.nio.*;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
import static android.hardware.camera2.CameraCharacteristics.*;

/** Classic little-endian DNG. Packed/original strip or independent JPEG tiles.
 * Never processes pixels through the viewfinder or converts them to RGB. */
final class CinemaDng {
    static final int W=4096,H=3072, HEADER=4096, PIXELS=W*H*2;
    static final long BYTES=HEADER+PIXELS;
    static final int[][] BAYER={{0,1,1,2},{1,0,2,1},{1,2,0,1},{2,1,1,0}};
    private static final int EXIF=1024, VALUES=1536;
    private final ByteBuffer b=ByteBuffer.allocate(HEADER).order(ByteOrder.LITTLE_ENDIAN);
    private int entries,table,tail=VALUES,previous;
    private void start(int base){table=base;entries=previous=0;b.position(base+2);}
    private void finish(){b.putShort(table,(short)entries);b.putInt(0);}
    private void tag(int tag,int type,int count,byte[] data){
        if(tag<=previous||b.position()+16>(table==8?EXIF:VALUES))throw new IllegalStateException("TIFF tags");
        previous=tag; entries++;
        b.putShort((short)tag).putShort((short)type).putInt(count);
        if(data.length<=4){
            b.put(data); for(int i=data.length;i<4;i++) b.put((byte)0);
        }else{
            b.putInt(tail);
            System.arraycopy(data,0,b.array(),tail,data.length);
            tail=(tail+data.length+3)&~3;
        }
    }
    private static ByteBuffer le(int n){return ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN);}
    private void bytes(int t,int... vals){
        byte[] d=new byte[vals.length];for(int i=0;i<d.length;i++)d[i]=(byte)vals[i];
        tag(t,1,d.length,d);
    }
    private void ascii(int t,String s){
        byte[] d=(s+"\0").getBytes(StandardCharsets.US_ASCII);tag(t,2,d.length,d);
    }
    private void shorts(int t,int... v){
        ByteBuffer data=le(v.length*2);for(int i:v)data.putShort((short)i);tag(t,3,v.length,data.array());
    }
    private void longs(int t,int... v){
        ByteBuffer data=le(v.length*4);for(int i:v)data.putInt(i);tag(t,4,v.length,data.array());
    }
    private void ratio(int t,int p,int q){tag(t,5,1,le(8).putInt(p).putInt(q).array());}
    private void matrix(int t,ColorSpaceTransform m){
        if(m==null)return;
        ByteBuffer values=le(72);
        for(int row=0;row<3;row++)for(int col=0;col<3;col++){
            Rational r=m.getElement(col,row);
            if(!r.isFinite())throw new IllegalArgumentException("无效颜色矩阵");
            values.putInt(r.getNumerator()).putInt(r.getDenominator());
        }
        tag(t,10,9,values.array());
    }
    private static int bcd(int x){return (x/10)*16+x%10;}
    static int orientation(int degrees){
        switch((degrees+360)%360){case 90:return 6;case 180:return 3;case 270:return 8;default:return 1;}
    }
    static void check(CameraCharacteristics info){
        Integer c=info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT);
        if(c==null||c<0||c>=4||info.get(SENSOR_INFO_WHITE_LEVEL)==null||
           info.get(SENSOR_BLACK_LEVEL_PATTERN)==null||info.get(SENSOR_COLOR_TRANSFORM1)==null||
           info.get(SENSOR_REFERENCE_ILLUMINANT1)==null)throw new IllegalArgumentException("缺少 Bayer RAW 标定数据");
    }
    private void header(CameraCharacteristics info,TotalCaptureResult result,TotalCaptureResult total,String lensId,String reel,int frame,
                        int fps,int orient,long wallMillis,PixelCodec.Bank bank){
        final int[] cfa=BAYER[info.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)];
        int[] black=new int[4]; info.get(SENSOR_BLACK_LEVEL_PATTERN).copyTo(black,0);
        float[] levels=result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL);
        if(levels!=null&&levels.length==4)for(int i=0;i<4;i++)black[i]=Math.max(0,Math.round(levels[i]));
        Integer white=result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        if(white==null||white<=0)white=info.get(SENSOR_INFO_WHITE_LEVEL);
        String time=new SimpleDateFormat("yyyy:MM:dd HH:mm:ss",Locale.US).format(new Date(wallMillis));
        b.put((byte)'I').put((byte)'I').putShort((short)42).putInt(8);
        start(8);
        longs(254,0);longs(256,W);longs(257,H);
        boolean jpeg=bank.actual==PixelCodec.JPEG;
        shorts(258,bank.actual==0?16:10); shorts(259,jpeg?7:1); shorts(262,32803);
        ascii(271,Build.MANUFACTURER);ascii(272,Build.MODEL);
        if(!jpeg)longs(273,HEADER);
        shorts(274,orient);shorts(277,1);
        if(!jpeg){longs(278,H);longs(279,bank.payload);}
        shorts(284,1);ascii(305,"RawFrame 1.18.0");ascii(306,time);
        if(jpeg){
            longs(322,W);longs(323,PixelCodec.TILE_H);
            longs(324,bank.offsets);longs(325,bank.counts);
        }
        shorts(33421,2,2);bytes(33422,cfa);longs(34665,EXIF);
        bytes(50706,1,4,0,0);bytes(50707,1,1,0,0);
        ascii(50708,Build.MANUFACTURER+" "+Build.MODEL+("3".equals(lensId)?" Tele":" Main"));
        bytes(50710,0,1,2);shorts(50711,1);shorts(50713,2,2);shorts(50714,black);longs(50717,white);
        Rect active=info.get(SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE);
        if(active==null||active.left<0||active.top<0||active.right>W||active.bottom>H||active.isEmpty())
            active=new Rect(0,0,W,H);
        longs(50719,0,0);longs(50720,active.width(),active.height());
        boolean dual=info.get(SENSOR_COLOR_TRANSFORM2)!=null&&info.get(SENSOR_REFERENCE_ILLUMINANT2)!=null;
        matrix(50721,info.get(SENSOR_COLOR_TRANSFORM1));
        if(dual)matrix(50722,info.get(SENSOR_COLOR_TRANSFORM2));
        matrix(50723,info.get(SENSOR_CALIBRATION_TRANSFORM1));
        if(dual) matrix(50724,info.get(SENSOR_CALIBRATION_TRANSFORM2));
        Rational[] neutral=result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
        RggbChannelVector gains=result.get(CaptureResult.COLOR_CORRECTION_GAINS);
        if(gains==null&&result!=total)gains=total.get(CaptureResult.COLOR_CORRECTION_GAINS);
        ByteBuffer balance=le(24);
        for(int i=0;i<3;i++){
            if(neutral!=null&&neutral.length==3&&neutral[i].isFinite()&&neutral[i].doubleValue()>0){
                balance.putInt(neutral[i].getNumerator()).putInt(neutral[i].getDenominator());
            }else if(gains!=null){
                float gain=i==0?gains.getRed():i==2?gains.getBlue():(gains.getGreenEven()+gains.getGreenOdd())*.5f;
                balance.putInt(1000000).putInt(Math.max(1,Math.round(1000000*gain)));
            }else balance.putInt(1).putInt(1);
        }
        tag(50728,5,3,balance.array());
        shorts(50778,info.get(SENSOR_REFERENCE_ILLUMINANT1).intValue());
        if(dual)shorts(50779,info.get(SENSOR_REFERENCE_ILLUMINANT2).intValue());
        longs(50829,active.top,active.left,active.bottom,active.right);
        matrix(50964,info.get(SENSOR_FORWARD_MATRIX1));
        if(dual)matrix(50965,info.get(SENSOR_FORWARD_MATRIX2));
        // Variable-rate still bursts carry sensor timings in frames.csv instead of movie timecode.
        if(fps>0){
            int sec=frame/fps;
            bytes(51043,bcd(frame%fps),bcd(sec%60),bcd(sec/60%60),bcd(sec/3600%24),0,0,0,0);
            tag(51044,10,1,le(8).putInt(fps).putInt(1).array());
        }
        ascii(51081,reel);
        finish();
        start(EXIF);
        Long ns=result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
        Integer iso=result.get(CaptureResult.SENSOR_SENSITIVITY);
        Float f=result.get(CaptureResult.LENS_APERTURE),mm=result.get(CaptureResult.LENS_FOCAL_LENGTH);
        if(ns==null||ns<1||ns>0xffffffffL||iso==null||iso<1)
            throw new IllegalArgumentException("缺少逐帧曝光数据");
        ratio(33434,ns.intValue(),1000000000);
        if(f!=null&&f>0)ratio(33437,Math.round(f*1000),1000);
        shorts(34855,iso);tag(36864,7,4,new byte[]{48,50,51,50});ascii(36867,time);ascii(36868,time);
        if(mm!=null&&mm>0)ratio(37386,Math.round(mm*1000),1000);
        ascii(37521,String.format(Locale.US,"%03d",wallMillis%1000));
        finish();b.clear();
    }
    private static void send(FileChannel ch, ByteBuffer src)throws IOException{
        while(src.hasRemaining())if(ch.write(src)<=0)throw new IOException("写入未完成");
    }
    static void write(File file, Image image, CameraCharacteristics info, TotalCaptureResult result,
                      TotalCaptureResult total,String lensId,String reel,int frame,int fps,int orient,long time,PixelCodec.Bank bank)throws IOException{
        if(image.getFormat()!=android.graphics.ImageFormat.RAW_SENSOR||image.getWidth()!=W||image.getHeight()!=H||
           ByteOrder.nativeOrder()!=ByteOrder.LITTLE_ENDIAN)throw new IOException("RAW 布局不符合预期");
        Image.Plane p=image.getPlanes()[0]; int stride=p.getRowStride();
        ByteBuffer raw=p.getBuffer().duplicate();raw.rewind();
        if(p.getPixelStride()!=2||stride<2*W||raw.remaining()<(H-1)*stride+2*W)
            throw new IOException("RAW 行跨度异常");
        CinemaDng d=new CinemaDng();
        d.header(info,result,total,lensId,reel,frame,fps,orient,time,bank);
        try(FileOutputStream out=new FileOutputStream(file);FileChannel ch=out.getChannel()){
            send(ch,d.b);
            if(bank.actual!=0){for(ByteBuffer body:bank.bodies)send(ch,body);}
            else if(stride==2*W){raw.limit(PIXELS);send(ch,raw);}
            else for(int y=0;y<H;y++){raw.limit(y*stride+W*2);raw.position(y*stride);send(ch,raw);}
            if(ch.position()!=HEADER+bank.payload)throw new IOException("DNG 文件长度异常");
        }
    }
}
