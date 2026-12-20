package lab.x200s.duet;
import android.content.*;
import android.content.pm.PackageManager;
import android.hardware.camera2.*;
import android.provider.MediaStore;
import org.json.*;
import java.util.*;
import java.io.File;

/** Read-only public API census. No vendor settings are written and no image data is queried. */
final class Oem {
    private final JSONObject observed=new JSONObject();
    private final JSONObject readings=new JSONObject();
    private static boolean relevant(String name){
        String s=name.toLowerCase(Locale.US);
        return s.contains("hdr")||s.contains("exposure")||s.contains("shutter")||s.contains("dualcam")
            ||s.contains("multicam")||s.contains("satsync")||s.contains("multiexp")||s.contains("stagger");
    }
    synchronized void sample(TotalCaptureResult r){
        try{
            observe("0",r);
            for(Map.Entry<String,TotalCaptureResult> e:r.getPhysicalCameraTotalResults().entrySet())
                observe(e.getKey(),e.getValue());
        }catch(Exception ignored){}
    }
    void observe(String id,CaptureResult r)throws Exception{
        if(r==null||observed.has(id))return;
        JSONObject types=new JSONObject(),info=new JSONObject();
        for(CaptureResult.Key<?> key:r.getKeys())if(relevant(key.getName())){
            try{
                Object v=r.get(key);
                if(v!=null)types.put(key.getName(),v.getClass().getSimpleName());
                if(key.getName().equals("vivo.feedback.hdrShortExpTime")&&v instanceof long[])
                    info.put(key.getName(),new JSONArray(Arrays.copyOf((long[])v,Math.min(8,((long[])v).length))));
                if(key.getName().equals("vivo.feedback.PreviewHDRRecommend")&&v instanceof int[])
                    info.put(key.getName(),new JSONArray(Arrays.copyOf((int[])v,Math.min(8,((int[])v).length))));
            }catch(RuntimeException ignored){}
        }
        observed.put(id,types);
        readings.put(id,info);
    }
    synchronized void save(Context c)throws Exception{
        JSONObject out=new JSONObject().put("device",android.os.Build.MODEL).put("firmware",android.os.Build.DISPLAY);
        final String permission="android.permission.SYSTEM_CAMERA";
        PackageManager pm=c.getPackageManager();
        out.put("systemCameraSelf",c.checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED)
            .put("systemCameraStock",pm.checkPermission(permission,"com.android.camera")==PackageManager.PERMISSION_GRANTED);
        JSONObject intents=new JSONObject();
        for(String action:new String[]{MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA,MediaStore.INTENT_ACTION_VIDEO_CAMERA,
                MediaStore.ACTION_IMAGE_CAPTURE,MediaStore.ACTION_VIDEO_CAPTURE}){
            ComponentName cn=new Intent(action).setPackage("com.android.camera").resolveActivity(pm);
            intents.put(action,cn==null?JSONObject.NULL:cn.flattenToShortString());
        }
        out.put("intents",intents).put("sampleTypes",observed).put("sampleReadings",readings);
        CameraManager cm=c.getSystemService(CameraManager.class);
        for(String id:new String[]{"0","2","4"}){
            CameraCharacteristics cc=cm.getCameraCharacteristics(id);
            TreeSet<String> req=new TreeSet<>(),res=new TreeSet<>(),phys=new TreeSet<>();
            for(CaptureRequest.Key<?> key:cc.getAvailableCaptureRequestKeys())req.add(key.getName());
            for(CaptureResult.Key<?> key:cc.getAvailableCaptureResultKeys())res.add(key.getName());
            List<CaptureRequest.Key<?>> p=cc.getAvailablePhysicalCameraRequestKeys();
            if(p!=null)for(CaptureRequest.Key<?> key:p)phys.add(key.getName());
            out.put(id,new JSONObject().put("request",new JSONArray(req)).put("result",new JSONArray(res))
                .put("physicalOverride",p==null?JSONObject.NULL:new JSONArray(phys)));
        }
        Recorder.write(new File(c.getFilesDir(),"oem.json"),out);
    }
}
