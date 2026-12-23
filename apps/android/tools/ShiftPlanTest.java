package lab.x200s.raw;

import java.io.*;
import java.awt.image.BufferedImage;
import java.nio.*;
import java.util.*;
import javax.imageio.ImageIO;

final class ShiftPlanTest {
    static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    public static void main(String[] args)throws Exception{
        int w=512,h=480;
        float[] md={64,64,64,64,1023};
        for(int cfa=0;cfa<4;cfa++){
            ByteBuffer b=ByteBuffer.allocate(w*h*2).order(ByteOrder.LITTLE_ENDIAN);
            check(ShiftPlan.detail(b,w,h,cfa,md)==0,"flat");
            for(int i=0;i<w*h;i++){
                int x=i%w,y=i/w;
                int site=(y&1)*2+(x&1);
                b.putShort((short)(site==(cfa^1)?200+(x%22)*10:400));
            }
            check(ShiftPlan.detail(b,w,h,cfa,md)>0,"green order");
        }
        float[] d=new float[16];double[] t=new double[16];Arrays.fill(t,100);
        int k=ShiftPlan.reference(t,d);check(k==7||k==8,"central anchor");
        d[2]=10;d[1]=100;t[1]=200;
        check(ShiftPlan.reference(t,d)==2,"exposure outlier");
        check(!ShiftPlan.compatible(1.5)&&!ShiftPlan.compatible(.65)&&ShiftPlan.compatible(1),"EV");
        for(int ref=0;ref<16;ref++){
            int mask=0;
            for(int j=0;j<16;j++)mask|=1<<ShiftPlan.source(j,ref);
            check(mask==65535&&ShiftPlan.source(0,ref)==ref,"bijection");
        }
        ByteArrayOutputStream jpeg=new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(64,32,BufferedImage.TYPE_INT_RGB),"jpg",jpeg);
        byte[] src=jpeg.toByteArray();
        for(int a:new int[]{1,3,6,8})for(int split:new int[]{0,1,2,14}){
            ByteArrayOutputStream dest=new ByteArrayOutputStream();
            OutputStream stream=new ShiftPlan.OrientedJpeg(dest,a);
            for(int j=0;j<split;j++)stream.write(src[j]);
            stream.write(src,split,src.length-split);
            stream.flush();
            byte[] out=dest.toByteArray();
            check(out.length==src.length+36&&out[2]==-1&&out[3]==-31&&out[5]==34&&out[30]==a,"EXIF");
            check(Arrays.equals(Arrays.copyOfRange(out,38,out.length),Arrays.copyOfRange(src,2,src.length)),"image data");
            check(ImageIO.read(new ByteArrayInputStream(out)).getWidth()==64,"JPEG decode");
            if(split==1&&args.length>0)try(OutputStream f=new FileOutputStream(new File(args[0],"orientation"+a+".jpg"))){f.write(out);}
        }
        System.out.println("Shift anchor, 4 Bayer orders, metadata reorder, EV gate, orientation and split JPEG stream passed");
    }
}
