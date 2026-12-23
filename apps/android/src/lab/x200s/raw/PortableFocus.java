package lab.x200s.raw;

import static android.hardware.camera2.CaptureRequest.*;

/** Camera2 settings and inverse viewfinder geometry. Coordinates here exclude the black bars. */
final class PortableFocus {
    static final int SCANNING=0,LOCKED=1,MISSED=2,TIMEOUT=3,FIXED=4,REJECTED=5,HIDE=6;

    static boolean has(int[] modes,int wanted){
        if(modes!=null)for(int mode:modes)if(mode==wanted)return true;
        return false;
    }
    static int mode(int[] modes,boolean video,boolean tap){
        if(tap&&has(modes,CONTROL_AF_MODE_AUTO))return CONTROL_AF_MODE_AUTO;
        int first=video?CONTROL_AF_MODE_CONTINUOUS_VIDEO:CONTROL_AF_MODE_CONTINUOUS_PICTURE;
        int second=video?CONTROL_AF_MODE_CONTINUOUS_PICTURE:CONTROL_AF_MODE_CONTINUOUS_VIDEO;
        if(has(modes,first))return first;
        if(has(modes,second))return second;
        if(tap&&has(modes,CONTROL_AF_MODE_MACRO))return CONTROL_AF_MODE_MACRO;
        // Leave the camera template alone when there's no continuous mode.
        return -1;
    }
    static float[] sensor(float x,float y,int angle,boolean mirror){
        if(mirror)x=1-x;
        switch(angle){
            case 90:return new float[]{y,1-x};
            case 180:return new float[]{1-x,1-y};
            case 270:return new float[]{1-y,x};
            default:return new float[]{x,y};
        }
    }
    /** The live stream sees a centered aspect-ratio crop inside the current zoom crop. */
    static int[] region(float x,float y,int left,int top,int width,int height,int pw,int ph){
        if(width<1||height<1||pw<1||ph<1||!Float.isFinite(x)||!Float.isFinite(y))return null;
        if((long)width*ph>(long)height*pw){
            int w=Math.max(1,(int)((long)height*pw/ph));
            left+=(width-w)/2;width=w;
        }else{
            int h=Math.max(1,(int)((long)width*ph/pw));
            top+=(height-h)/2;height=h;
        }
        int side=Math.max(1,Math.min(width,height)/8);
        int a=left+Math.min(width-side,Math.max(0,Math.round(x*width)-side/2));
        int b=top+Math.min(height-side,Math.max(0,Math.round(y*height)-side/2));
        return new int[]{a,b,side};
    }
    private PortableFocus(){}
}
