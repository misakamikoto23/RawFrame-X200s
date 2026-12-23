package lab.x200s.raw;

import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.params.ColorSpaceTransform;
import android.hardware.camera2.params.RggbChannelVector;
import android.util.Rational;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;

/** Camera2 RAW colour metadata shared by the portable HDR and Log pipelines.
 * Four physical CFA gains, then column-major camera to linear sRGB D65.
 * The forward-matrix fallback is approximate and must be identified in reports. */
final class PortableColor {
    final float[] gains=new float[4],matrix=new float[9];
    String wbSource,ccmSource;
    private static final float[] XYZ_D50={3.133856f,-1.616867f,-.490615f,-.978768f,1.916142f,.033454f,.071945f,-.228991f,1.405243f};

    static boolean supports(CameraCharacteristics info,List<CaptureResult.Key<?>> keys){
        return (keys.contains(CaptureResult.COLOR_CORRECTION_GAINS)||keys.contains(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT))&&
               (keys.contains(CaptureResult.COLOR_CORRECTION_TRANSFORM)||info.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)!=null||
                    info.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)!=null);
    }
    void read(CameraCharacteristics info,int cfa,CaptureResult r)throws IOException{
        RggbChannelVector wb=r.get(CaptureResult.COLOR_CORRECTION_GAINS);
        if(wb!=null){
            wbSource="COLOR_CORRECTION_GAINS";
            for(int j=0;j<4;j++)gains[j]=j==cfa?wb.getRed():j==(cfa^3)?wb.getBlue():
                j<2?wb.getGreenEven():wb.getGreenOdd();
        }else{
            Rational[] n=r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT);
            if(n==null||n.length!=3)throw new IOException("缺少 RAW 白平衡或中性点");
            wbSource="SENSOR_NEUTRAL_COLOR_POINT";
            for(int j=0;j<4;j++)gains[j]=n[1].floatValue()/n[j==cfa?0:j==(cfa^3)?2:1].floatValue();
        }
        ColorSpaceTransform c=r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM);
        if(c!=null){
            for(int j=0;j<9;j++)matrix[j]=c.getElement(j/3,j%3).floatValue();
            if(RawColor.normalize(matrix)){ccmSource="COLOR_CORRECTION_TRANSFORM";return;}
        }
        // Camera2 forward matrices map white-balanced camera coordinates to XYZ D50.
        // This single-illuminant approximation is explicitly identified in the report.
        ColorSpaceTransform forward=info.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2);
        ccmSource="SENSOR_FORWARD_MATRIX2 (approximate)";
        if(forward==null){
            forward=info.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1);
            ccmSource="SENSOR_FORWARD_MATRIX1 (approximate)";
        }
        if(forward==null)throw new IOException("缺少 RAW 颜色矩阵");
        float[] values=new float[9];
        for(int i=0;i<9;i++)values[i]=forward.getElement(i%3,i/3).floatValue();
        fromForward(values);
    }
    void fromForward(float[] values)throws IOException{
        Arrays.fill(matrix,0f);
        for(int col=0;col<3;col++)for(int row=0;row<3;row++)for(int k=0;k<3;k++)
            matrix[3*col+row]+=XYZ_D50[3*row+k]*values[k*3+col];
        if(!RawColor.normalize(matrix))throw new IOException("参考帧颜色矩阵无效");
    }
}
