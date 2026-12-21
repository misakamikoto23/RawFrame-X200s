package lab.x200s.raw;

import android.app.*;
import android.content.*;
import android.graphics.ImageFormat;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.*;
import android.os.Build;
import android.util.Size;
import android.widget.Toast;
import java.util.*;
import static android.hardware.camera2.CameraCharacteristics.*;

/** Only Camera2 characteristics and codec declarations. Streams are negotiated on open. */
final class DeviceCatalog {
    static final String PREF="cameraCatalog14";
    static volatile DeviceCatalog current;
    final List<Lens> lenses=new ArrayList<>();
    final String report;
    final boolean pro;
    static final class Output {
        final int format;
        final Size size;
        Output(int f,Size s){format=f;size=s;}
        String name(){
            switch(format){
                case ImageFormat.RAW_SENSOR:return "RAW_SENSOR";
                case ImageFormat.RAW10:return "RAW10";
                case ImageFormat.RAW12:return "RAW12";
                default:return "JPEG";
            }
        }
        boolean raw(){return format!=ImageFormat.JPEG;}
        String label(){return name()+"  ·  "+size.getWidth()+" × "+size.getHeight();}
        String key(){return format+"@"+size;}
    }
    static long pixels(Size s){return (long)s.getWidth()*s.getHeight();}
    private static void append(Set<Size> all,Size[] sizes){
        if(sizes!=null)for(Size s:sizes)if(s!=null&&s.getWidth()>0&&s.getHeight()>0)all.add(s);
    }
    static final class Lens {
        final String id,physical,key,name;
        final CameraCharacteristics info;
        final List<Output> outputs=new ArrayList<>();
        final List<PortableVideo.Option> video;
        final List<PortableVideo.Option> hlg=new ArrayList<>();
        final List<Output> logSources=new ArrayList<>();
        final boolean manual;
        final List<Size> previews=new ArrayList<>();
        final int angle,rank;
        final boolean front;
        final String description;
        Lens(String id,String physical,CameraCharacteristics c){
            this.id=id;this.physical=physical;info=c;
            key=physical==null?id:id+"/"+physical;
            Integer rotation=c.get(SENSOR_ORIENTATION);angle=rotation==null?90:rotation;
            front=Integer.valueOf(LENS_FACING_FRONT).equals(c.get(LENS_FACING));
            float[] mm=c.get(LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            name=(front?"前置":"后置")+" "+key+(mm==null||mm.length==0?"":String.format(Locale.US," · %.1f mm",mm[0]));
            StreamConfigurationMap map=c.get(SCALER_STREAM_CONFIGURATION_MAP);
            if(map==null)throw new IllegalArgumentException("没有输出表");
            Size[] surface=map.getOutputSizes(SurfaceTexture.class);
            if(surface!=null)for(Size s:surface)if(s!=null&&pixels(s)>0)previews.add(s);
            if(previews.isEmpty())throw new IllegalArgumentException("无取景尺寸");
            StringBuilder text=new StringBuilder(name).append("\n");
            int[] formats=map.getOutputFormats();
            for(int fmt:new int[]{ImageFormat.RAW_SENSOR,ImageFormat.RAW12,ImageFormat.RAW10,ImageFormat.JPEG}){
                if(!has(formats,fmt))continue;
                Set<Size> unique=new LinkedHashSet<>();
                try{append(unique,map.getOutputSizes(fmt));}catch(RuntimeException ignored){}
                try{append(unique,map.getHighResolutionOutputSizes(fmt));}catch(RuntimeException ignored){}
                List<Size> sizes=new ArrayList<>(unique);
                sizes.sort((a,b)->Long.compare(pixels(b),pixels(a)));
                // Prefer a normal binned size over a huge multi-hundred-MB frame.
                sizes.sort(Comparator.comparingInt(s->pixels(s)>26000000L?1:0));
                for(Size s:sizes){
                    if((fmt==ImageFormat.RAW10||fmt==ImageFormat.RAW12)&&((s.getWidth()&3)!=0||(s.getHeight()&1)!=0))continue;
                    Output output=new Output(fmt,s);
                    outputs.add(output);
                    if(output.raw())text.append(output.label()).append("\n");
                }
            }
            if(!hasRaw())text.append("无公开可读 RAW\n");
            if(has(formats,ImageFormat.RAW_PRIVATE))text.append("RAW_PRIVATE 仅厂商处理\n");
            text.append("白电平 ").append(c.get(SENSOR_INFO_WHITE_LEVEL)).append(" · CFA ").append(c.get(SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)).append("\n");
            List<PortableVideo.Option> opts;
            try{opts=PortableVideo.options(c);}catch(RuntimeException e){opts=Collections.emptyList();}
            video=opts;
            boolean manualSensor=false;
            try{
                manualSensor=has(c.get(REQUEST_AVAILABLE_CAPABILITIES),REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
                    &&c.get(SENSOR_INFO_EXPOSURE_TIME_RANGE)!=null&&c.get(SENSOR_INFO_SENSITIVITY_RANGE)!=null
                    &&c.get(SENSOR_INFO_MAX_FRAME_DURATION)!=null;
                for(Output o:outputs)if(o.raw()&&pixels(o.size)<=26000000L
                        &&PortableLog.supports(c,o.format,o.size.getWidth(),o.size.getHeight())
                        &&!logOptions(o).isEmpty())logSources.add(o);
            }catch(RuntimeException|LinkageError ignored){}
            manual=manualSensor;
            try{hlg.addAll(PortableHlg.options(c,video));}catch(RuntimeException|LinkageError ignored){}
            String avc=null,hevc=null;
            for(PortableVideo.Option o:video){
                if(o.hevc&&hevc==null)hevc=o.label();
                if(!o.hevc&&avc==null)avc=o.label();
            }
            text.append(avc==null?"未匹配 H.264":avc).append("\n").append(hevc==null?"未匹配 HEVC":hevc).append("\n");
            text.append("RAW → Log  ·  ").append(logSources.isEmpty()?logReason():logSources.size()+" 种输入，8 位编码").append("\n")
                .append("HDR 照片  ·  ").append(outputs.stream().anyMatch(this::canHdr)?"RAW 三张 ±1 EV":hdrReason()).append("\n")
                .append("HDR 录像  ·  ").append(hlg.isEmpty()?"未匹配 HLG10 与 SDR 取景组合":hlg.get(0).label()).append("\n");
            text.append("RAW 超分  ·  ");
            boolean any=false;
            for(int n:ShiftBracket.MODES)if(outputs.stream().anyMatch(o->canShift(o,n))){
                text.append(n==ShiftBracket.HDR?"HDR 48":String.valueOf(n)).append(" 张  ");any=true;
            }
            text.append(any?"\n":"未匹配可用的 RAW 与进程内存范围\n");
            description=text.toString();
            rank=(hasRaw()?0:16)+(front?8:0)+(physical==null?0:3)+(hasRaw()&&outputs.get(0).format!=ImageFormat.RAW_SENSOR?1:0);
        }
        boolean hasRaw(){return !outputs.isEmpty()&&outputs.get(0).raw();}
        String logReason(){
            return !hasRaw()?"镜头未公开 RAW":video.isEmpty()?"无匹配的视频编码器":"未匹配 Bayer 校准、尺寸或编码档位";
        }
        boolean canHdr(Output o){
            return manual&&o!=null&&o.raw()&&pixels(o.size)<=26000000L
                &&PortableHdr.supports(info,o.format,o.size.getWidth(),o.size.getHeight());
        }
        String hdrReason(){
            return !hasRaw()?"镜头未公开 RAW":!manual?"镜头未开放手动曝光":"请选择有 Bayer 校准的 RAW（≤ 2600 万像素）";
        }
        boolean canShift(Output o,int n){
            return o!=null&&o.raw()&&ShiftBracket.valid(n)&&(n!=ShiftBracket.HDR||manual)
                &&PortableShift.supports(info,o.format,o.size.getWidth(),o.size.getHeight(),n);
        }
        int rawRate(Output o){
            try{
                long ns=info.get(SCALER_STREAM_CONFIGURATION_MAP).getOutputMinFrameDuration(o.format,o.size);
                if(ns>0)return (int)Math.max(1,1_001_000_030L/ns);
            }catch(RuntimeException ignored){}
            return 0;
        }
        List<PortableVideo.Option> logOptions(Output o){
            List<PortableVideo.Option> choices=new ArrayList<>();
            if(o==null||!o.raw())return choices;
            for(PortableVideo.Option v:video){
                if(v.width>o.size.getWidth()||v.height>o.size.getHeight())continue;
                choices.add(v);
            }
            // Keep conservative 1080p as the first choice. The sensor can run slower than the encoder.
            choices.sort(Comparator.comparingInt(v->(v.hevc?4:0)+(v.width==1920&&v.height==1080?0:
                v.width==1280&&v.height==720?1:v.width>1920?2:3)));
            return choices;
        }
        List<Size> previewSizes(double aspect){
            List<Size> list=new ArrayList<>(previews);
            list.sort(Comparator.comparingDouble(s->previewScore(s,aspect)));
            List<Size> pick=new ArrayList<>();
            pick.add(list.get(0));
            for(Size s:list)if(pixels(s)<=640L*480&&!s.equals(pick.get(0))){pick.add(s);break;}
            return pick;
        }
        private static double previewScore(Size s,double aspect){
            return (pixels(s)>1920L*1080?10:0)+Math.abs(s.getWidth()/(double)s.getHeight()-aspect)*6+
                    Math.abs(Math.log(pixels(s)/(1280.*720)));
        }
    }
    private static boolean has(int[] a,int n){if(a!=null)for(int x:a)if(x==n)return true;return false;}
    private static boolean main10(){
        try{
            for(MediaCodecInfo i:new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()){
                if(!i.isEncoder()||i.isAlias()||!i.isHardwareAccelerated())continue;
                try{
                    MediaCodecInfo.CodecCapabilities c=i.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC);
                    if(!has(c.colorFormats,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010)||
                       !c.getVideoCapabilities().areSizeAndRateSupported(3840,2160,30))continue;
                    for(MediaCodecInfo.CodecProfileLevel p:c.profileLevels)
                        if(p.profile==MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)return true;
                }catch(RuntimeException ignored){}
            }
        }catch(RuntimeException ignored){}
        return false;
    }
    private void add(CameraManager manager,String id,String physical,StringBuilder report){
        try{
            Lens l=new Lens(id,physical,manager.getCameraCharacteristics(physical==null?id:physical));
            report.append("\n").append(l.description);
            if(!l.outputs.isEmpty()||!l.video.isEmpty())lenses.add(l);
        }catch(CameraAccessException|RuntimeException ex){
            report.append("\n镜头 ").append(physical==null?id:id+"/"+physical).append(" 不可用 · ")
                    .append(ex.getClass().getSimpleName()).append("\n");
        }
    }
    private DeviceCatalog(Context app)throws Exception{
        CameraManager manager=app.getSystemService(CameraManager.class);
        String[] ids=manager.getCameraIdList();
        StringBuilder text=new StringBuilder(Build.MANUFACTURER+" "+Build.MODEL+"  ·  Android "+Build.VERSION.RELEASE+
            "\nCamera2 与编码器声明能力，实际组合以会话和录制结果为准。\n");
        List<String> direct=Arrays.asList(ids);
        for(String id:ids){
            add(manager,id,null,text);
            try{
                for(String p:new TreeSet<>(manager.getCameraCharacteristics(id).getPhysicalCameraIds()))
                    if(!direct.contains(p))add(manager,id,p,text);
            }catch(CameraAccessException|RuntimeException ignored){}
        }
        lenses.sort(Comparator.comparingInt(l->l.rank));
        if(lenses.isEmpty())throw new IllegalStateException("没有可访问的 Camera2 镜头，请检查相机权限与隐私开关");
        boolean p010=main10(),calibrated=false;
        for(Lens l:lenses)if(l.key.equals("0")&&Build.VERSION.SDK_INT>=33&&
            "vivo".equalsIgnoreCase(Build.MANUFACTURER)&&"V2458A".equalsIgnoreCase(Build.MODEL)){
            try{
                StreamConfigurationMap map=l.info.get(SCALER_STREAM_CONFIGURATION_MAP);
                calibrated=Arrays.asList(map.getOutputSizes(ImageFormat.RAW_SENSOR)).contains(new Size(4096,3072))&&
                    Arrays.asList(map.getOutputSizes(ImageFormat.YUV_420_888)).contains(new Size(640,480));
                if(calibrated){CinemaDng.check(l.info);System.loadLibrary("rawcodec");}
            }catch(RuntimeException|LinkageError ex){calibrated=false;}
        }
        pro=calibrated&&p010;
        text.append("\n4K30 HEVC Main10 / P010  ·  ").append(p010?"已声明":"未匹配")
            .append("\n推荐  ·  ").append(pro?"X200s 专用模式":"通用模式").append("\n通用录像无音轨。Log 和 HDR 须通过实际开流与保存检查。");
        report=text.toString();
    }
    static synchronized DeviceCatalog load(Context app,boolean force)throws Exception{
        if(force)current=null;
        if(current==null){
            DeviceCatalog c=new DeviceCatalog(app);
            android.content.pm.PackageInfo pkg=app.getPackageManager().getPackageInfo(app.getPackageName(),0);
            String version=pkg.firstInstallTime+"/"+pkg.lastUpdateTime+"/"+Build.FINGERPRINT;
            SharedPreferences prefs=app.getSharedPreferences(PREF,Context.MODE_PRIVATE);
            boolean fresh=force||!version.equals(prefs.getString("version",""));
            SharedPreferences.Editor edit=prefs.edit();
            if(fresh)edit.clear();
            edit.putString("version",version).putString("report",c.report).apply();
            current=c;
        }
        return current;
    }
    static void switchTo(Activity a,boolean portable){
        a.getSharedPreferences(PREF,0).edit().putBoolean("portable",portable).apply();
        a.startActivity(new Intent(a,portable?PortableActivity.class:MainActivity.class));a.finish();
    }
    static void show(Activity a,String status){
        DeviceCatalog d=current;if(d==null)return;
        String msg=status+"\n\n"+d.report;
        new AlertDialog.Builder(a).setTitle("设备检测").setMessage(msg)
            .setNeutralButton("复制报告",(v,i)->{
                a.getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("原帧设备检测",msg));
                Toast.makeText(a,"检测结果已复制",Toast.LENGTH_SHORT).show();
            }).setNegativeButton("重新检测",(v,i)->{
                a.startActivity(new Intent(a,StartActivity.class).putExtra("rescan",true));a.finish();
            }).setPositiveButton("完成",null).show();
    }
}
