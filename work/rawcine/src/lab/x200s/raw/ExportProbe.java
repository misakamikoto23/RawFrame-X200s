package lab.x200s.raw;

import android.app.Activity;
import android.content.*;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.*;
import android.view.*;
import android.widget.TextView;
import java.io.*;
import java.nio.*;
import org.json.*;

/** Fixed synthetic source only. This entry point has no camera, file picker or path arguments. */
public final class ExportProbe extends Activity {
    private TextView status;
    private volatile boolean abort;
    private volatile ExportJob work;
    private static final int W=3840,H=2160;
    private void line(String text){runOnUiThread(()->{if(!isDestroyed())status.setText(text);});}
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        if(getIntent().getBooleanExtra("layout",false)){
            startActivity(new Intent(this,PlaybackActivity.class).putExtra("syntheticLayout",true));
            finish();return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status=new TextView(this);status.setTextSize(18);status.setTextColor(0xffffce69);status.setGravity(Gravity.CENTER);
        status.setText("原帧  ·  4K 合成色阶\n正在准备导出测试");setContentView(status);
        new Thread(this::runTests,"Synthetic 4K export").start();
    }
    @Override protected void onPause(){
        abort=true;
        ExportJob j=work;if(j!=null)j.stop();
        super.onPause();
    }
    private void check()throws IOException{
        if(abort||getSystemService(PowerManager.class).getCurrentThermalStatus()>=PowerManager.THERMAL_STATUS_CRITICAL)
            throw new InterruptedIOException("测试中止");
    }
    private void runTests(){
        JSONObject root=new JSONObject();JSONArray runs=new JSONArray();
        File folder=null;
        try{
            folder=new File(Take.root(this).getParentFile(),"ExportReports");
            if(!folder.isDirectory()&&!folder.mkdirs())throw new IOException("报告目录不可用");
            root.put("start",System.currentTimeMillis()).put("runs",runs).put("done",false)
                .put("version","1.5.1").put("device",Build.MODEL);
            MovieTake.json(folder,"Synthetic-15.json",root);
            ExportJob.recover(this);
            int[] fps={18,24,30,30},angle={90,270,0,180},look={13,14,15,1};
            for(int i=0;i<4;i++){
                check();
                JSONObject record=new JSONObject();runs.put(record);
                LogProfile profile=LogProfile.values()[i];
                int frames=fps[i]+3;
                record.put("fps",fps[i]).put("angle",angle[i]).put("sourceFrames",frames);
                File synthetic=new File(getCacheDir(),"rawframe-generated-scale-v15.mp4");
                if(synthetic.exists()&&!synthetic.delete())throw new IOException("合成缓存不可用");
                boolean success=false;
                try{
                    String label="原帧  ·  合成测试  "+(i+1)+" / 4\n"+profile.label+"   "+fps[i]+"p\n";
                    line(label+"正在生成 4K 10 位色阶");
                    generate(synthetic,frames,fps[i],angle[i]);
                    check();long n=synthetic.length();
                    work=new ExportJob(this,(p,t)->line(label+t+"  "+p+"%"));
                    record.put("job",work.report);
                    work.run(Uri.fromFile(synthetic),profile,look[i],true);
                    if(synthetic.length()!=n||work.report.getInt("frames")!=frames||
                       work.report.getInt("rotation")!=angle[i])throw new IOException("帧数、方向或原片校验失败");
                    if(!work.report.getJSONObject("ramp").getBoolean("verified"))
                        throw new IOException("合成色阶回读不符");
                    record.put("sourceBytes",n).put("keptUntilCheck",true);
                    success=true;
                }catch(Throwable ex){
                    record.put("error",ex.toString());
                    StringBuilder trace=new StringBuilder();
                    for(StackTraceElement e:ex.getStackTrace()){trace.append(e.toString()).append(" / ");if(trace.length()>500)break;}
                    record.put("trace",trace.toString());
                }finally{
                    record.put("sourceRemoved",!synthetic.exists()||synthetic.delete()).put("pass",success);
                    work=null;
                    MovieTake.json(folder,"Synthetic-15.json",root);
                }
                if(!success)break;
            }
        }catch(Throwable ex){try{root.put("error",ex.toString());}catch(Exception ignored){}}
        finally{
            try{
                root.put("end",System.currentTimeMillis()).put("done",true);
                if(folder!=null)MovieTake.json(folder,"Synthetic-15.json",root);
            }catch(Exception ignored){}
            runOnUiThread(this::finishAndRemoveTask);
        }
    }
    private void generate(File path,int frames,int fps,int angle)throws Exception{
        ByteBuffer src=ByteBuffer.allocateDirect(W*H*3).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer line=ByteBuffer.allocate(W*2).order(ByteOrder.LITTLE_ENDIAN);
        for(int x=0;x<W;x++)line.putShort((short)((95+740*x/W)<<6));
        for(int y=0;y<H;y++)src.put(line.array());
        for(int x=0;x<W;x++)line.putShort(2*x,(short)(512<<6));
        for(int y=0;y<H/2;y++){
            if(y==H*3/8)for(int x=0;x<W;x+=2){
                line.putShort(x*2,(short)((x<W/2?457:577)<<6));
                line.putShort(x*2+2,(short)((x<W/2?580:452)<<6));
            }
            src.put(line.array());
        }
        try(LogEncoder e=new LogEncoder(W,H,fps,false,true,true)){
            e.startFile(path,angle);
            for(int i=0;i<frames;i++){
                check();e.drain();ByteBuffer dst=e.acquireP010();dst.clear();src.rewind();dst.put(src);
                dst.order(ByteOrder.LITTLE_ENDIAN);
                for(int y=0;y<32;y++)for(int x=i*64;x<i*64+48;x++)
                    dst.putShort((y*W+x)*2,(short)(780<<6));
                e.submitP010(1000000L+Math.round(i*1000000.0/fps));e.drain();
            }
            JSONObject output=e.finish();
            if(!output.optBoolean("valid")||output.getInt("frames")!=frames)throw new IOException("合成原片无效");
        }
    }
    // Read a scaled frame of our test pattern in memory. This compares the look
    // and orientation, while bit depth is verified independently in the HEVC SPS.
    static JSONObject sample(Context c,Uri uri,LogProfile profile,int look)throws Exception{
        try(MediaMetadataRetriever m=new MediaMetadataRetriever()){
            m.setDataSource(c,uri);
            int angle=Integer.parseInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            Bitmap b=m.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    angle%180==0?960:540,angle%180==0?540:960);
            if(b==null)throw new IOException("无法读取合成色阶");
            try{
                FloatBuffer lut=LogMonitor.exportLut(profile,look);
                JSONArray measured=new JSONArray(),predicted=new JSONArray();
                int worst=0,delta=0;
                for(int i=0;i<10;i++){
                    double x=(i+.5)/10;
                    int code=95+(int)(740*x),lo=code>>5;
                    double f=(code&31)/32.;
                    double sx=angle==90||angle==270?.5:angle==180?1-x:x;
                    double sy=angle==0||angle==180?.5:angle==270?1-x:x;
                    int pixel=b.getPixel((int)(b.getWidth()*sx),(int)(b.getHeight()*sy));
                    for(int k=0;k<3;k++){
                        int p=(int)Math.round(255*((1-f)*lut.get(4*1123*lo+k)+f*lut.get(4*1123*(lo+1)+k)));
                        int v=(pixel>>(16-8*k))&255;
                        measured.put(v);predicted.put(p);worst=Math.max(worst,Math.abs(v-p));
                        delta+=Math.abs(v-(code>>2));
                    }
                }
                JSONObject r=new JSONObject().put("rgb8",measured).put("expected",predicted)
                        .put("maxError8",worst).put("meanChange8",delta/30.).put("verified",worst<20&&delta>200);
                return r;
            }finally{b.recycle();}
        }
    }
}
