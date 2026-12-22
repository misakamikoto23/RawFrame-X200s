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
        final PortableRate rate;
        Output(int f,Size s,PortableRate rate){format=f;size=s;this.rate=rate;}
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
    private static <T> T read(CameraCharacteristics c,CameraCharacteristics.Key<T> key){
        try{return c.get(key);}catch(RuntimeException e){return null;}
    }
    private static boolean dynamicWhite(CameraCharacteristics c){
        try{
            List<CaptureResult.Key<?>> keys=c.getAvailableCaptureResultKeys();
            return keys!=null&&keys.contains(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL);
        }catch(RuntimeException e){return false;}
    }
    private static boolean exposureKeys(CameraCharacteristics c){
        try{
            int[] modes=read(c,CONTROL_AE_AVAILABLE_MODES);
            if(modes!=null&&modes.length>0&&!has(modes,CaptureRequest.CONTROL_AE_MODE_OFF))return false;
            List<CaptureRequest.Key<?>> keys=c.getAvailableCaptureRequestKeys();
            return keys!=null&&keys.contains(CaptureRequest.CONTROL_AE_MODE)
                &&keys.contains(CaptureRequest.SENSOR_EXPOSURE_TIME)&&keys.contains(CaptureRequest.SENSOR_SENSITIVITY)
                &&keys.contains(CaptureRequest.SENSOR_FRAME_DURATION);
        }catch(RuntimeException e){return false;}
    }
    private static PortableRate timing(StreamConfigurationMap map,int fmt,Size size,
                                       boolean highOnly,Integer white,boolean dynamic){
        if(fmt==ImageFormat.JPEG)return null;
        long min=0,stall=-1;
        try{min=map.getOutputMinFrameDuration(fmt,size);}catch(RuntimeException ignored){}
        try{stall=map.getOutputStallDuration(fmt,size);}catch(RuntimeException ignored){}
        int bits=fmt==ImageFormat.RAW_SENSOR?16:fmt==ImageFormat.RAW12?12:10;
        return new PortableRate(pixels(size),bits,highOnly,min,stall,white==null?0:white,dynamic);
    }
    static final class Lens {
        final String id,physical,key,name;
        final CameraCharacteristics info;
        final List<Output> outputs=new ArrayList<>();
        private final Output fast;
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
            Integer rotation=read(c,SENSOR_ORIENTATION);angle=rotation==null?90:rotation;
            front=Integer.valueOf(LENS_FACING_FRONT).equals(read(c,LENS_FACING));
            float[] mm=read(c,LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
            name=(front?"前置":"后置")+" "+key+(mm==null||mm.length==0?"":String.format(Locale.US," · %.1f mm",mm[0]));
            StreamConfigurationMap map=c.get(SCALER_STREAM_CONFIGURATION_MAP);
            if(map==null)throw new IllegalArgumentException("没有输出表");
            Size[] surface=null;
            try{surface=map.getOutputSizes(SurfaceTexture.class);}catch(RuntimeException ignored){}
            if(surface==null||surface.length==0)surface=map.getOutputSizes(ImageFormat.PRIVATE);
            if(surface!=null)for(Size s:surface)if(s!=null&&pixels(s)>0)previews.add(s);
            if(previews.isEmpty())throw new IllegalArgumentException("无取景尺寸");
            StringBuilder text=new StringBuilder(name).append("\n");
            text.append("AF 模式 ").append(Arrays.toString(read(c,CONTROL_AF_AVAILABLE_MODES)))
                .append("  ·  对焦区域上限 ").append(read(c,CONTROL_MAX_REGIONS_AF))
                .append("  ·  最近对焦屈光度 ").append(read(c,LENS_INFO_MINIMUM_FOCUS_DISTANCE)).append("\n");
            Integer white=read(c,SENSOR_INFO_WHITE_LEVEL);
            boolean dynamic=dynamicWhite(c),nativeRaw=false;
            int[] formats=null;
            try{formats=map.getOutputFormats();}catch(RuntimeException ignored){}
            List<PortableRate> rates=new ArrayList<>();
            // Query every public format, even on HALs with incomplete format lists.
            for(int fmt:new int[]{ImageFormat.RAW_SENSOR,ImageFormat.RAW12,ImageFormat.RAW10,ImageFormat.JPEG}){
                Set<Size> regular=new LinkedHashSet<>();
                try{append(regular,map.getOutputSizes(fmt));}catch(RuntimeException ignored){}
                Set<Size> unique=new LinkedHashSet<>(regular);
                try{append(unique,map.getHighResolutionOutputSizes(fmt));}catch(RuntimeException ignored){}
                List<Size> sizes=new ArrayList<>(unique);
                sizes.sort((a,b)->Long.compare(pixels(b),pixels(a)));
                // Prefer a normal binned size over a huge multi-hundred-MB frame.
                sizes.sort(Comparator.comparingInt(s->pixels(s)>26000000L?1:0));
                for(Size s:sizes){
                    if((fmt==ImageFormat.RAW10||fmt==ImageFormat.RAW12)&&((s.getWidth()&3)!=0||(s.getHeight()&1)!=0))continue;
                    PortableRate rate=timing(map,fmt,s,!regular.contains(s),white,dynamic);
                    Output output=new Output(fmt,s,rate);
                    outputs.add(output);
                    if(rate!=null)rates.add(rate);
                    if(fmt==ImageFormat.RAW_SENSOR)nativeRaw=true;
                }
            }
            if(rates.isEmpty()){
                fast=null;text.append("无公开可读 RAW\n");
            }else{
                Output initial=outputs.get(PortableRate.balanced(rates));
                // JPEG follows all RAW modes and never participates in the ranking.
                outputs.subList(0,rates.size()).sort(Comparator.comparing(o->o.rate));
                fast=outputs.get(0);
                outputs.remove(initial);outputs.add(0,initial);
                text.append("默认  ·  ").append(initial.label()).append("\n连拍优先  ·  ").append(fast.label())
                    .append("\n按最短帧时与停顿估算，未含取景、处理与写盘。默认兼顾像素和电平。\n");
                for(Output o:outputs)if(o.raw())text.append(o.label()).append("\n  ").append(o.rate.detail()).append("\n");
            }
            if(has(formats,ImageFormat.RAW_PRIVATE))text.append("RAW_PRIVATE 仅厂商处理\n");
            text.append("白电平 ").append(white).append(dynamic?"（可动态回报）":"")
                .append(" · CFA ").append(read(c,SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)).append("\n");
            List<PortableVideo.Option> opts;
            try{opts=PortableVideo.options(c);}catch(RuntimeException e){opts=Collections.emptyList();}
            video=opts;
            boolean advertised=has(read(c,REQUEST_AVAILABLE_CAPABILITIES),REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
            android.util.Range<Long> time=read(c,SENSOR_INFO_EXPOSURE_TIME_RANGE);
            android.util.Range<Integer> gain=read(c,SENSOR_INFO_SENSITIVITY_RANGE);
            Long maxFrame=read(c,SENSOR_INFO_MAX_FRAME_DURATION);
            manual=(advertised||exposureKeys(c))&&time!=null&&time.getLower()>0
                &&gain!=null&&gain.getLower()>0&&maxFrame!=null&&maxFrame>=time.getLower();
            if(manual&&!advertised)text.append("手动曝光  ·  按请求键与参数范围试用，需实拍核验\n");
            for(Output o:outputs)try{
                if(o.raw()&&pixels(o.size)<=26000000L
                        &&PortableLog.supports(c,o.format,o.size.getWidth(),o.size.getHeight())
                        &&!logOptions(o).isEmpty())logSources.add(o);
            }catch(RuntimeException|LinkageError ignored){}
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
            rank=(hasRaw()?0:16)+(front?8:0)+(physical==null?0:3)+(hasRaw()&&!nativeRaw?1:0);
        }
        boolean hasRaw(){return !outputs.isEmpty()&&outputs.get(0).raw();}
        Output fastRaw(){return fast;}
        String rateLabel(Output o){
            return o==null||o.rate==null?"":(o==fast?"连拍优先 · ":"")+o.rate.label();
        }
        long minFrameNs(Output o){return o==null||o.rate==null?0:o.rate.minNs;}
        long stallNs(Output o){return o==null||o.rate==null?0:Math.max(0,o.rate.stallNs);}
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
            long ns=minFrameNs(o);
            return ns>0?(int)Math.max(1,1_001_000_030L/ns):0;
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
        text.append("\n通用超分  ·  ").append(PortableNativeShift.available()?
            "C++ 局部配准 / Java 广域复核":"Java 仿射兼容").append("\n");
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
