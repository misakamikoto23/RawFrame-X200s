package lab.x200s.raw;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.*;
import android.hardware.camera2.params.OisSample;
import android.os.Handler;
import android.os.SystemClock;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.json.JSONArray;
import org.json.JSONObject;

/** Optional telemetry for a single foreground RAW burst. The camera handler
 * collects samples through stop(). The disk executor then owns the report.
 * No RAW buffers are retained. None of these measurements drive fusion. */
final class ShiftMotion implements SensorEventListener {
    // 204.8 s at the requested 200 Hz. Each result may cover a 2 s HDR exposure.
    private static final int PERIOD_US=5000,MAX_GYRO=40960,MAX_OIS_PER_FRAME=4096,MAX_FRAMES=64;
    private static final CaptureRequest.Key<Integer> DATA=CaptureRequest.STATISTICS_OIS_DATA_MODE;
    private static final int ON=CaptureRequest.STATISTICS_OIS_DATA_MODE_ON;
    private final Context context;
    private final File folder;
    private final Handler cam;
    private final String lensId;
    private final Capabilities logical,selected;
    private final Set<String> warnings=new LinkedHashSet<>();
    private final List<Frame> frames=new ArrayList<>(MAX_FRAMES);
    private final List<Gyro> gyro=new ArrayList<>();
    private final HandheldMotion stability=new HandheldMotion();
    private volatile int sampleCount,frameCount,gyroCount;
    private SensorManager manager;
    private Sensor sensor;
    private boolean started,requestAvailable,requestUsed,restored;
    private volatile boolean registered;
    private volatile boolean stopped;
    private boolean physicalKey;
    private int invalidGyro,invalidOis,nonIncreasingGyro,readErrors;
    private long startedNs,stoppedNs;
    private CaptureRequest.Builder owner;
    private Integer priorMode;
    private JSONObject summary;

    private final class Capabilities {
        final Integer clock;
        boolean oisData;
        final int[] stabilization;
        Capabilities(CameraCharacteristics c){
            clock=read(c,CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE);
            stabilization=read(c,CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION);
            int[] modes=read(c,CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES);
            if(modes!=null)for(int m:modes)if(m==ON)oisData=true;
        }
        private <T> T read(CameraCharacteristics info,CameraCharacteristics.Key<T> key){
            try{return info==null?null:info.get(key);}
            catch(RuntimeException ex){readErrors++;warning(key.getName(),ex);return null;}
        }
        boolean realtime(){return Integer.valueOf(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME).equals(clock);}
    }
    ShiftMotion(Context context,File folder,CameraCharacteristics logical,CameraCharacteristics selected,
                String lensId,Handler cam){
        this.context=context;this.folder=folder;this.cam=cam;this.lensId=lensId;
        this.logical=new Capabilities(logical);
        this.selected=selected==logical?this.logical:new Capabilities(selected);
        try{
            List<CaptureRequest.Key<?>> keys=logical==null?null:logical.getAvailableCaptureRequestKeys();
            requestAvailable=keys!=null&&keys.contains(DATA);
        }catch(RuntimeException ex){warning("OIS request keys",ex);}
        try{
            List<CaptureRequest.Key<?>> keys=logical==null?null:logical.getAvailablePhysicalCameraRequestKeys();
            physicalKey=keys!=null&&keys.contains(DATA);
        }catch(RuntimeException ex){warning("OIS physical keys",ex);}
    }
    int oisSamples(){return sampleCount;}
    int oisFrames(){return frameCount;}
    int gyroSamples(){return gyroCount;}
    HandheldMotion.Hint hint(long nowNs){
        return registered?stability.at(nowNs):HandheldMotion.Hint.UNAVAILABLE;
    }
    boolean oisRequested(){return owner!=null;}
    private void warning(String where,Exception ex){warnings.add(where+" / "+ex.getClass().getSimpleName());}

    /** The ordinary logical request builder can change only logical keys.
     * Ask for statistics only and restore the builder's original value. */
    void request(CaptureRequest.Builder builder,boolean enable){
        if(stopped)return;
        if(!enable){
            if(owner==null)return;
            try{
                if(!Integer.valueOf(ON).equals(priorMode))owner.set(DATA,priorMode);
                restored=true;owner=null;
            }catch(RuntimeException ex){warning("OIS metadata restore",ex);}
            return;
        }
        if(builder==null||owner!=null||!logical.oisData||!requestAvailable)return;
        try{
            priorMode=builder.get(DATA);
            if(!Integer.valueOf(ON).equals(priorMode))builder.set(DATA,ON);
            owner=builder;requestUsed=true;restored=false;
        }catch(RuntimeException ex){warning("OIS metadata request",ex);}
    }

    void start(){
        if(started||stopped)return;
        started=true;startedNs=SystemClock.elapsedRealtimeNanos();
        if(!logical.oisData||!requestAvailable)warnings.add("Logical OIS metadata request unavailable");
        try{
            manager=context.getSystemService(SensorManager.class);
            if(manager!=null&&cam!=null){
                sensor=manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
                if(sensor==null)sensor=manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED);
                if(sensor!=null)registered=manager.registerListener(this,sensor,PERIOD_US,0,cam);
            }
        }catch(RuntimeException ex){warning("gyroscope registration",ex);}
        if(!registered)warnings.add("Gyroscope unavailable");
    }
    private static final class Gyro {
        final long ns;
        final int accuracy;
        final float x,y,z;
        final boolean bias;
        final float bx,by,bz;
        Gyro(SensorEvent event,boolean bias){
            ns=event.timestamp;accuracy=event.accuracy;
            float[] v=event.values;
            x=v[0];y=v[1];z=v[2];
            this.bias=bias;
            bx=bias?v[3]:0;by=bias?v[4]:0;bz=bias?v[5]:0;
        }
    }
    @Override public void onAccuracyChanged(Sensor s,int accuracy){}
    @Override public void onSensorChanged(SensorEvent e){
        if(stopped||!registered||e==null||e.sensor!=sensor)return;
        if(gyro.size()>=MAX_GYRO){warnings.add("Gyroscope buffer full");return;}
        float[] v=e.values;
        if(e.timestamp<0||v==null||v.length<3||!Float.isFinite(v[0])||!Float.isFinite(v[1])||!Float.isFinite(v[2])){
            invalidGyro++;return;
        }
        if(!gyro.isEmpty()&&e.timestamp<=gyro.get(gyro.size()-1).ns)nonIncreasingGyro++;
        boolean bias=sensor.getType()==Sensor.TYPE_GYROSCOPE_UNCALIBRATED&&v.length>=6&&
                Float.isFinite(v[3])&&Float.isFinite(v[4])&&Float.isFinite(v[5]);
        Gyro sample=new Gyro(e,bias);
        gyro.add(sample);gyroCount=gyro.size();
        stability.add(sample.ns,sample.x-sample.bx,sample.y-sample.by,sample.z-sample.bz);
    }

    private <T> T get(CaptureResult result,CaptureResult.Key<T> key){
        try{return result==null?null:result.get(key);}
        catch(RuntimeException ex){readErrors++;warning(key.getName(),ex);return null;}
    }
    private static long ns(Long v){return v==null||v<0?-1:v;}
    private static Long present(long value){return value<0?null:value;}
    private final class Result {
        final String source;
        final long number,start,exposure,skew;
        final Integer stabilization,dataMode;
        final ShiftMotionTime timing;
        // Retain only packed primitive values, not framework sample objects.
        // 64 frames x 2 results x 4096 samples x 16 bytes <= 8 MiB payload.
        final long[] times;
        final float[] shifts;
        int samples;
        Result(String source,CaptureResult r){
            this.source=source;number=r.getFrameNumber();
            start=ns(get(r,CaptureResult.SENSOR_TIMESTAMP));
            exposure=ns(get(r,CaptureResult.SENSOR_EXPOSURE_TIME));
            skew=ns(get(r,CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW));
            timing=new ShiftMotionTime(start,exposure,skew);
            stabilization=get(r,CaptureResult.LENS_OPTICAL_STABILIZATION_MODE);
            dataMode=get(r,CaptureResult.STATISTICS_OIS_DATA_MODE);
            OisSample[] raw=get(r,CaptureResult.STATISTICS_OIS_SAMPLES);
            int limit=raw==null?0:Math.min(raw.length,MAX_OIS_PER_FRAME);
            times=new long[limit];shifts=new float[2*limit];
            if(raw!=null&&limit<raw.length)warnings.add("OIS sample list truncated");
            for(int i=0;i<limit;i++){
                OisSample s=raw[i];
                if(s==null||s.getTimestamp()<0||!Float.isFinite(s.getXshift())||!Float.isFinite(s.getYshift()))
                    invalidOis++;
                else{
                    times[samples]=s.getTimestamp();
                    shifts[2*samples]=s.getXshift();shifts[2*samples+1]=s.getYshift();
                    samples++;
                }
            }
        }
    }
    private final class Frame {
        final int index;
        final String active;
        final Result parent,physical,raw,primary;
        final Capabilities camera;
        Frame(int index,CaptureResult chosen,TotalCaptureResult total){
            this.index=index;
            active=get(total,CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID);
            parent=total==null?null:new Result("logical",total);
            CaptureResult child=chosen==total?null:chosen;
            if(child==null&&total!=null){
                try{child=total.getPhysicalCameraResults().get(lensId);}
                catch(RuntimeException ex){warning("physical result",ex);}
            }
            physical=child==null||child==total?null:new Result("physical",child);
            raw=chosen==total?parent:physical;
            camera=raw==parent?logical:selected;
            // A logical result can describe a different lens from a physical
            // RAW stream. Keep both sets in CSV, but count one series per frame.
            Result other=raw==parent?physical:parent;
            boolean matched=other!=null&&other.number==raw.number&&
                    (other==physical||Objects.equals(active,lensId));
            primary=raw.samples>0?raw:matched&&other.samples>0?other:null;
        }
    }
    void onFrame(int index,CaptureResult chosen,TotalCaptureResult total){
        if(stopped||!started)return;
        if(frames.size()>=MAX_FRAMES){warnings.add("Frame metadata buffer full");return;}
        if(chosen==null){warnings.add("Missing selected camera result");return;}
        try{
            Frame frame=new Frame(index,chosen,total);
            frames.add(frame);
            if(frame.primary!=null){sampleCount+=frame.primary.samples;frameCount++;}
        }catch(RuntimeException ex){warning("motion metadata",ex);}
    }

    private static void row(StringBuilder out,Object... fields){
        for(int i=0;i<fields.length;i++){
            if(i>0)out.append(',');
            if(fields[i]==null)continue;
            String value=fields[i].toString();
            if(value.indexOf(',')>=0||value.indexOf('"')>=0||value.indexOf('\n')>=0||value.indexOf('\r')>=0)
                out.append('"').append(value.replace("\"","\"\"")).append('"');
            else out.append(value);
        }
        out.append('\n');
    }
    private interface Rows {void write(Writer out)throws IOException;}
    private void write(JSONArray files,String name,Rows rows){
        try{
            if(folder==null||!folder.isDirectory())throw new IOException("Missing report folder");
            File file=new File(folder,name);
            if(!file.createNewFile())throw new IOException("Already exists");
            try(Writer out=new BufferedWriter(new OutputStreamWriter(
                    new FileOutputStream(file),StandardCharsets.UTF_8),32768)){
                rows.write(out);
            }
            files.put(name);
        }catch(Exception ex){warning(name,ex);}
    }
    // Use one reusable row for high-rate numeric telemetry. The only text
    // fields here are fixed source and timing labels, with no CSV separators.
    private static final class Lines {
        final Writer out;
        final StringBuilder line=new StringBuilder(192);
        final char[] buf=new char[256];
        Lines(Writer out){this.out=out;}
        void send()throws IOException{
            int n=line.append('\n').length();
            if(n>buf.length)out.write(line.toString());
            else{
                android.text.TextUtils.getChars(line,0,n,buf,0);
                out.write(buf,0,n);
            }
            line.setLength(0);
        }
        void ois(Frame frame,Result r)throws IOException{
            if(r==null)return;
            for(int i=0;i<r.samples;i++){
                long t=r.times[i];
                line.append(frame.index).append(',').append(r.number).append(',').append(r.source)
                    .append(',').append(r==frame.primary).append(',').append(t)
                    .append(',').append(r.shifts[2*i]).append(',').append(r.shifts[2*i+1])
                    .append(',').append(r.timing.reference()).append(',');
                if(r.timing.available())line.append(t-r.timing.mid);
                send();
            }
        }
        void gyro(Gyro s)throws IOException{
            line.append(s.ns).append(',').append(s.x).append(',').append(s.y).append(',')
                .append(s.z).append(',').append(s.accuracy).append(',');
            if(s.bias)line.append(s.bx).append(',').append(s.by).append(',').append(s.bz);
            else line.append(",,");
            send();
        }
    }
    private void report(JSONObject out)throws Exception{
        JSONArray files=new JSONArray();
        out.put("frames",frames.size()).put("lensId",lensId).put("files",files)
                .put("oisSamples",sampleCount).put("oisFrames",frameCount).put("gyroSamples",gyroCount)
                .put("gyroRegistered",registered).put("gyroType",sensor==null?JSONObject.NULL:sensor.getType())
                .put("gyroRequestedPeriodUs",PERIOD_US).put("gyroInvalid",invalidGyro)
                .put("gyroNonIncreasing",nonIncreasingGyro).put("oisInvalid",invalidOis).put("readErrors",readErrors)
                .put("logicalOisDataSupported",logical.oisData).put("selectedOisDataSupported",selected.oisData)
                .put("logicalRequestKey",requestAvailable).put("physicalRequestKey",physicalKey)
                .put("oisRequest",requestUsed?"logical":"none")
                .put("oisRequestRestored",restored).put("stabilizationChangedByApp",false)
                .put("logicalTimestampSource",logical.clock==null?JSONObject.NULL:logical.clock)
                .put("selectedTimestampSource",selected.clock==null?JSONObject.NULL:selected.clock)
                .put("selectedStabilizationModes",selected.stabilization==null?JSONObject.NULL:new JSONArray(selected.stabilization))
                .put("startElapsedNs",startedNs).put("finishElapsedNs",stoppedNs)
                .put("oisUnits","pre-correction active array pixels, +x right, +y down")
                .put("gyroUnits","rad/s, device axes, elapsedRealtimeNanos")
                .put("timing","array center if skew available, otherwise first row; deltas = sample - mid")
                .put("oisCounting","primary series only; sample deltas use own result clock");
        if(gyro.size()>1&&nonIncreasingGyro==0)
            out.put("gyroMeanHz",(gyro.size()-1)*1e9/(gyro.get(gyro.size()-1).ns-gyro.get(0).ns));
        // Bounded to MAX_FRAMES rows. Compute coverage even if CSV I/O fails.
        StringBuilder f=new StringBuilder("index,frame_number,lens_id,raw_result,active_physical_id,physical_frame,physical_sensor_ns,logical_sensor_ns,"+
                "raw_sensor_ns,exposure_ns,rolling_skew_ns,first_row_mid_ns,estimated_center_mid_ns,mid_reference,"+
                "physical_lens_ois_mode,physical_ois_data_mode,logical_lens_ois_mode,logical_ois_data_mode,ois_source,ois_samples,"+
                "camera_clock,gyro_comparable,gyro_nearest_ns,gyro_delta_ns,gyro_before_ns,gyro_after_ns,gyro_samples_in_exposure\n");
        int childFrames=0,comparable=0,bracketed=0,allSamples=0,lensOn=0,statsOn=0;
        for(Frame frame:frames){
            Result raw=frame.raw,p=frame.physical,l=frame.parent,source=frame.primary;
            if(p!=null)childFrames++;
            if(Integer.valueOf(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE_ON).equals(raw.stabilization))lensOn++;
            if(Integer.valueOf(ON).equals(raw.dataMode))statsOn++;
            allSamples+=(p==null?0:p.samples)+(l==null?0:l.samples);
            ShiftMotionTime time=raw.timing;
            ShiftMotionTime.Match match=new ShiftMotionTime.Match(time,frame.camera.realtime());
            if(match.comparable){
                comparable++;
                for(Gyro s:gyro)match.add(s.ns);
                if(match.bracketed())bracketed++;
            }
            row(f,frame.index,raw.number,lensId,raw.source,frame.active,p==null?null:p.number,
                    p==null?null:present(p.start),l==null?null:present(l.start),present(raw.start),present(raw.exposure),
                    present(raw.skew),present(time.firstMid),present(time.centerMid),time.reference(),
                    p==null?null:p.stabilization,p==null?null:p.dataMode,l==null?null:l.stabilization,l==null?null:l.dataMode,
                    source==null?null:source.source,source==null?0:source.samples,frame.camera.clock,match.comparable,
                    present(match.nearest),match.delta(),present(match.before),present(match.after),match.comparable?match.inside:null);
        }
        out.put("physicalResultFrames",childFrames).put("gyroComparableFrames",comparable)
                .put("gyroBracketedFrames",bracketed).put("oisRowsIncludingSecondary",allSamples)
                .put("rawLensOisOnFrames",lensOn).put("rawOisDataOnFrames",statsOn);
        if(frameCount==0)warnings.add("No attributable OIS samples");
        if(comparable<frames.size())warnings.add("Camera clock or exposure unavailable for gyro matching");
        if(bracketed<comparable)warnings.add("Gyro coverage incomplete");
        write(files,"motion_frames.csv",w->w.append(f));
        write(files,"motion_ois.csv",w->{
            w.write("index,frame_number,source,primary,timestamp_ns,shift_x_px,shift_y_px,mid_reference,delta_to_source_mid_ns\n");
            Lines lines=new Lines(w);
            for(Frame frame:frames){lines.ois(frame,frame.physical);lines.ois(frame,frame.parent);}
        });
        write(files,"motion_gyro.csv",w->{
            w.write("timestamp_ns,x_rad_s,y_rad_s,z_rad_s,accuracy,bias_x_rad_s,bias_y_rad_s,bias_z_rad_s\n");
            Lines lines=new Lines(w);
            for(Gyro s:gyro)lines.gyro(s);
        });
    }
    // Camera handler only. Freeze the end timestamp here, not after DNG I/O.
    void stop(){
        if(stopped)return;
        stoppedNs=SystemClock.elapsedRealtimeNanos();
        if(manager!=null&&sensor!=null){
            try{manager.unregisterListener(this,sensor);}
            catch(RuntimeException ex){warning("gyroscope release",ex);}
        }
        request(owner,false);
        owner=null;
        stopped=true;
    }
    // Disk executor only, submitted after stop(). Late sensor events cannot
    // mutate the captured arrays. Release them before fusion allocates buffers.
    JSONObject finish(){
        if(!stopped)throw new IllegalStateException("Stop motion sampling before reporting");
        if(summary!=null)return summary;
        summary=new JSONObject();
        try{report(summary);}catch(Exception ex){warning("motion report",ex);}
        finally{frames.clear();gyro.clear();}
        try{summary.put("warnings",new JSONArray(warnings));}catch(Exception ignored){}
        return summary;
    }
}
