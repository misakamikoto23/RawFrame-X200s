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
    private static final String REPORT="Synthetic-18.json";
    private void line(String text){runOnUiThread(()->{if(!isDestroyed())status.setText(text);});}
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        if(getIntent().getBooleanExtra("layout",false)){
            startActivity(new Intent(this,PlaybackActivity.class).putExtra("syntheticLayout",true));
            finish();return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        status=new TextView(this);status.setTextSize(18);status.setTextColor(0xffffce69);status.setGravity(Gravity.CENTER);
        android.widget.ScrollView page=new android.widget.ScrollView(this);
        page.setFillViewport(true);SafeArea.bind(this,page);
        page.addView(status,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        status.setText("原帧  ·  4K 合成色阶\n正在准备导出测试");setContentView(page);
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
                    .put("version","1.18.0").put("device",Build.MODEL);
            MovieTake.json(folder,REPORT,root);
            ExportJob.recover(this);
            LogProfile[] profiles={LogProfile.SLOG3,LogProfile.SLOG2,LogProfile.VLOG,LogProfile.LOGC3,
                    LogProfile.RFLOG,LogProfile.RFLOG};
            int[] fps={18,24,30,30,30,30},angle={90,270,0,180,0,90};
            int[] look={13,14,15,1,1,LookCatalog.STANDARD_709},evTenths={-10,0,0,0,0,7};
            for(int i=0;i<profiles.length;i++){
                check();
                JSONObject record=new JSONObject();runs.put(record);
                LogProfile profile=profiles[i];
                int frames=fps[i]+3;
                record.put("profile",profile.name()).put("fps",fps[i]).put("angle",angle[i]).put("sourceFrames",frames);
                File synthetic=new File(getCacheDir(),"rawframe-generated-scale-v18.mp4");
                if(synthetic.exists()&&!synthetic.delete())throw new IOException("合成缓存不可用");
                boolean success=false;
                try{
                    String label="原帧  ·  合成测试  "+(i+1)+" / "+profiles.length+"\n"+profile.label+"   "+fps[i]+"p\n";
                    line(label+"正在生成 4K 10 位色阶");
                    if(profile==LogProfile.RFLOG)
                        record.put("rgbMatrixProbe",verifyRfMatrix(look[i],evTenths[i]));
                    generate(synthetic,frames,fps[i],angle[i],profile,record);
                    boolean nclx=LogTags.embed(synthetic,profile);
                    if(profile==LogProfile.RFLOG)record.put("containerNclxVerified",nclx);
                    record.put("embeddedTagsVerified",true);
                    check();long n=synthetic.length();
                    work=new ExportJob(this,(p,t)->line(label+t+"  "+p+"%"));
                    record.put("job",work.report);
                    work.run(Uri.fromFile(synthetic),profile,look[i],evTenths[i],true);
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
                    MovieTake.json(folder,REPORT,root);
                }
                if(!success)break;
            }
        }catch(Throwable ex){try{root.put("error",ex.toString());}catch(Exception ignored){}}
        finally{
            try{
                root.put("end",System.currentTimeMillis()).put("done",true);
                if(folder!=null)MovieTake.json(folder,REPORT,root);
            }catch(Exception ignored){}
            runOnUiThread(this::finishAndRemoveTask);
        }
    }
    private void generate(File path,int frames,int fps,int angle,LogProfile profile,JSONObject record)throws Exception{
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
        try(LogEncoder e=LogEncoder.forCamera(W,H,fps,LogBitrate.AUTO,profile)){
            e.startFile(path,angle);
            for(int i=0;i<frames;i++){
                check();e.drain();ByteBuffer dst=e.acquireP010();dst.clear();src.rewind();dst.put(src);
                dst.order(ByteOrder.LITTLE_ENDIAN);
                for(int y=0;y<32;y++)for(int x=i*64;x<i*64+48;x++)
                    dst.putShort((y*W+x)*2,(short)(780<<6));
                e.submitP010(1000000L+Math.round(i*1000000.0/fps));e.drain();
            }
            JSONObject output=e.finish();
            int id=profile==LogProfile.RFLOG?9:1;
            record.put("sourceSpsMatrix",output.optInt("spsMatrix",-1))
                  .put("sourceSpsPrimaries",output.optInt("spsPrimaries",-1))
                  .put("sourceSpsTransfer",output.optInt("spsTransfer",-1));
            if(!output.optBoolean("valid")||output.getInt("frames")!=frames||
                    output.optInt("spsMatrix",-1)!=id||output.optInt("spsPrimaries",-1)!=id||
                    output.optInt("spsTransfer",-1)!=2||output.optInt("spsFullRange")!=1)
                throw new IOException("合成原片色彩标记或帧数无效");
        }
    }
    // A gray ramp alone cannot tell BT.709 and BT.2020 Y'CbCr matrices apart.
    // Put six constant 2x2 chromatic patches through the actual P010 shader.
    // Verify the SDR samples before lossy encoding, independent of the device
    // player, using the analytical inverse and a CPU interpolation of the LUT.
    private static JSONObject verifyRfMatrix(int look,int evTenths)throws Exception{
        int[][] patches={{560,0,-70},{530,-140,130},{320,100,110},{650,-120,-70},{320,0,120},{430,105,0}};
        int w=patches.length*2;
        ByteBuffer y=ByteBuffer.allocateDirect(4*w).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer uv=ByteBuffer.allocateDirect(2*w).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer dst=ByteBuffer.allocateDirect(6*w).order(ByteOrder.LITTLE_ENDIAN);
        for(int[] p:patches){
            short word=(short)(p[0]<<6);
            y.putShort(word).putShort(word);
            uv.putShort((short)((p[1]+512)<<6)).putShort((short)((p[2]+512)<<6));
        }
        for(int x=0;x<w;x++)y.putShort(y.getShort(2*x));
        y.flip();uv.flip();
        try(ExportGpu gpu=new ExportGpu(w,2,LogProfile.RFLOG,look,evTenths,true)){
            gpu.render(y,w*2,uv,w*2,dst);
        }
        FloatBuffer cube=LogMonitor.exportLut(LogProfile.RFLOG,look,evTenths);
        int worst=0;
        for(int i=0;i<patches.length;i++){
            int[] p=patches[i];
            double r=p[0]+1.4746*p[2],b=p[0]+1.8814*p[1];
            double g=(p[0]-.2627*r-.0593*b)/.678;
            double[] rgb={0,0,0};
            int x=(int)(r/32),j=(int)(g/32),z=(int)(b/32);
            double fx=r/32-x,fy=g/32-j,fz=b/32-z;
            for(int k=0;k<8;k++){
                int a=k&1,d=(k>>1)&1,t=k>>2;
                double weight=(a==1?fx:1-fx)*(d==1?fy:1-fy)*(t==1?fz:1-fz);
                int offset=4*((x+a)+33*(j+d)+1089*(z+t));
                for(int c=0;c<3;c++)rgb[c]+=cube.get(offset+c)*weight;
            }
            double lum=.2126*rgb[0]+.7152*rgb[1]+.0722*rgb[2];
            int[] expected={(int)Math.round(1023*lum),(int)Math.round(512+1023*(rgb[2]-lum)/1.8556),
                    (int)Math.round(512+1023*(rgb[0]-lum)/1.5748)};
            for(int c=0;c<3;c++){
                int pos=4*i+(c==0?0:4*w+2*(c-1));
                int got=(dst.getShort(pos)&65535)>>>6;
                worst=Math.max(worst,Math.abs(got-expected[c]));
            }
        }
        if(worst>3)throw new IOException("RF-Log BT.2020 色块验证失败，最大误差 "+worst);
        return new JSONObject().put("patches",patches.length).put("maximumError10",worst);
    }
    // Read a scaled frame of our test pattern in memory. This compares the look
    // and orientation, while bit depth is verified independently in the HEVC SPS.
    static JSONObject sample(Context c,Uri uri,LogProfile profile,int look,int evTenths)throws Exception{
        try(MediaMetadataRetriever m=new MediaMetadataRetriever()){
            m.setDataSource(c,uri);
            int angle=Integer.parseInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            Bitmap b=m.getScaledFrameAtTime(0,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    angle%180==0?960:540,angle%180==0?540:960);
            if(b==null)throw new IOException("无法读取合成色阶");
            try{
                FloatBuffer lut=LogMonitor.exportLut(profile,look,evTenths);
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
                // A full-range ramp expanded as legal levels can be only 13
                // codes off in RF-Log Soft 709. Check both 709 ramps strictly.
                int tolerance=look==1||look==LookCatalog.STANDARD_709?8:19;
                JSONObject r=new JSONObject().put("rgb8",measured).put("expected",predicted)
                        .put("maxError8",worst).put("meanChange8",delta/30.).put("tolerance8",tolerance)
                        .put("verified",worst<=tolerance&&delta>200);
                return r;
            }finally{b.recycle();}
        }
    }
}
