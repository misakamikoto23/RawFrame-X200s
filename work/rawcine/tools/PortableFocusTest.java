package lab.x200s.raw;

import static lab.x200s.raw.PortableFocus.*;
import static android.hardware.camera2.CaptureRequest.*;

public final class PortableFocusTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    public static void main(String[] args){
        int[] supported={CONTROL_AF_MODE_OFF,CONTROL_AF_MODE_AUTO,CONTROL_AF_MODE_CONTINUOUS_PICTURE,
            CONTROL_AF_MODE_CONTINUOUS_VIDEO};
        check(mode(supported,false,true)==CONTROL_AF_MODE_AUTO);
        check(mode(supported,true,false)==CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        check(mode(supported,false,false)==CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        check(mode(new int[]{CONTROL_AF_MODE_CONTINUOUS_VIDEO},false,true)==CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        check(mode(new int[]{CONTROL_AF_MODE_MACRO},false,true)==CONTROL_AF_MODE_MACRO);
        check(mode(new int[]{CONTROL_AF_MODE_OFF,CONTROL_AF_MODE_EDOF},true,true)<0);
        check(mode(null,false,true)<0);
        float[][] expected={{.25f,.75f},{.75f,.75f},{.75f,.25f},{.25f,.25f}};
        for(int k=0;k<4;k++){
            float[] p=sensor(.25f,.75f,k*90,false),q=sensor(.75f,.75f,k*90,true);
            for(int j=0;j<2;j++)check(p[j]==expected[k][j]&&p[j]==q[j]);
        }
        // A 16:9 stream on a 4:3 sensor must never place the ROI in the hidden rows.
        for(int i=0;i<=100;i++){
            int[] box=region(i*.01f,(100-i)*.01f,10,20,4096,3072,1920,1080);
            check(box[0]>=10&&box[0]+box[2]<=4106&&box[1]>=404&&box[1]+box[2]<=2708);
        }
        int[] mid=region(.5f,.5f,15,23,3200,1800,1440,1080);
        check(mid[0]+mid[2]/2==1615&&mid[1]+mid[2]/2==923);
        check(region(Float.NaN,0,0,0,40,20,10,5)==null);
        System.out.println("PortableFocus OK: AF modes, quadrants, front mirror, crop offset and edge regions");
    }
}
