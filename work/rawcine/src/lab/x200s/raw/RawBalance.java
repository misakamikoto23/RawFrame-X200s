package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.util.Locale;

/** Per-session white balance. Freeze the corrected four gains AND the camera
 * transform, so that removing the card cannot undo the measurement via AWB. */
final class RawBalance {
    static final class Lock {
        private final float[] gains,matrix;
        final int cfa;
        final boolean exposureLocked;
        final float green,inputScale,exposureEv;
        private Lock(Lock source){
            gains=source.gains;matrix=source.matrix;cfa=source.cfa;
            green=source.green;exposureLocked=false;inputScale=1f;exposureEv=0f;
        }
        Lock(float[] wb,float[] ccm,int cfa,RawColor.Card card,boolean calibrateExposure){
            gains=wb.clone();matrix=ccm.clone();this.cfa=cfa;
            RawColor.apply(gains,cfa,card.trim);
            green=card.green;
            exposureLocked=calibrateExposure;
            inputScale=calibrateExposure?card.scale18():1f;
            exposureEv=(float)(Math.log(inputScale)/Math.log(2));
        }
        void copyTo(float[] wb,float[] ccm){
            System.arraycopy(gains,0,wb,0,4);
            System.arraycopy(matrix,0,ccm,0,9);
        }
    }
    private volatile Lock current;
    // Immutable after publication. This per-lens transform operates on linear
    // Rec.709, after the camera transform and before the selected log gamut.
    volatile float[] trim;
    static float[] parse(String source){
        if(source==null||source.length()>512)throw new IllegalArgumentException("只需粘贴三行矩阵系数");
        String[] parts=source.trim().split("[\\s,，;；]+");
        if(parts.length!=9)throw new IllegalArgumentException("请按行粘贴 9 个矩阵系数");
        float[] t=new float[9];
        for(int i=0;i<9;i++){
            try{t[i]=Float.parseFloat(parts[i]);}
            catch(NumberFormatException e){throw new IllegalArgumentException("请使用小数点和空格分隔的数字");}
            if(!Float.isFinite(t[i])||Math.abs(t[i]-(i%4==0?1:0))>.5f)
                throw new IllegalArgumentException("修正幅度超出 0.5，请核对色卡数据");
        }
        for(int i=0;i<9;i+=3){
            float s=t[i]+t[i+1]+t[i+2];
            if(Math.abs(s-1)>.005f)throw new IllegalArgumentException("矩阵每行之和需接近 1");
        }
        float det=t[0]*(t[4]*t[8]-t[5]*t[7])-t[1]*(t[3]*t[8]-t[5]*t[6])
                +t[2]*(t[3]*t[7]-t[4]*t[6]);
        if(det<.25f||det>3f)throw new IllegalArgumentException("矩阵退化或放大过度，请检查色卡");
        for(int i=0;i<9;i+=3){
            float s=t[i]+t[i+1]+t[i+2];
            t[i]/=s;t[i+1]/=s;t[i+2]/=s;
        }
        return t;
    }
    static void combine(float[] t,float[] camera){
        for(int i=0;i<9;i+=3){
            float r=camera[i],g=camera[i+1],b=camera[i+2];
            camera[i]=t[0]*r+t[1]*g+t[2]*b;
            camera[i+1]=t[3]*r+t[4]*g+t[5]*b;
            camera[i+2]=t[6]*r+t[7]*g+t[8]*b;
        }
    }
    private volatile boolean waiting;
    private boolean pendingExposure,accepted;
    synchronized boolean accepted(){return accepted;}
    private String notice;
    Lock get(int cfa){
        Lock value=current;
        return value!=null&&value.cfa==cfa?value:null;
    }
    boolean locked(){return current!=null;}
    boolean exposureLocked(){Lock value=current;return value!=null&&value.exposureLocked;}
    synchronized void removeExposure(){
        if(current!=null&&current.exposureLocked)current=new Lock(current);
    }
    float exposureEv(){Lock value=current;return value==null?0f:value.exposureEv;}
    boolean waiting(){return waiting;}
    void request(){request(false);}
    synchronized void request(boolean calibrateExposure){
        notice=null;accepted=false;pendingExposure=calibrateExposure;waiting=true;
    }
    synchronized void cancel(){waiting=false;pendingExposure=false;notice=null;}
    synchronized void clear(){cancel();current=null;}
    synchronized String result(){String value=notice;notice=null;return value;}
    synchronized void sample(ByteBuffer raw,int stride,int x,int y,int cfa,float[] black,
                             int white,float[] wb,float[] ccm){
        if(!waiting)return;
        try{
            RawColor.Card card=RawColor.sample(raw,stride,x,y,cfa,black,white,wb);
            Lock measured=new Lock(wb,ccm,cfa,card,pendingExposure);
            notice=pendingExposure?String.format(Locale.US,"白平衡已锁定 · 灰卡修正 %+.2f EV",measured.exposureEv)
                    :"已按灰卡锁定白平衡";
            current=measured;accepted=true;
        }catch(IllegalArgumentException e){
            // On failure retain the previous lock, if any.
            notice=e.getMessage();
        }finally{pendingExposure=false;waiting=false;}
    }
}
