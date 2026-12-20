package lab.x200s.probe;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.*;
import android.os.*;
import android.util.AtomicFile;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

public final class MainActivity extends Activity {
    static final int BG=0xff0d151f, PANEL=0xff172534, FG=0xfff0f6f9, DIM=0xffb5c6d4, GREEN=0xff70e6c9, GOLD=0xffffce82;
    final ExecutorService worker=Executors.newSingleThreadExecutor();
    final HandlerThread callbacks=new HandlerThread("camera-events");
    final AtomicBoolean cancel=new AtomicBoolean();
    final List<String> ids=new ArrayList<>();
    final List<String> names=new ArrayList<>();
    Handler events;
    LinearLayout box,results,info;
    Button action,export,select,options;
    TextView status,desc;
    ProgressBar progress;
    AtomicFile file;
    volatile String saved="";
    JSONObject report;
    JSONArray runs;
    boolean busy,ready;
    int selected,mode;
    static final String[] baseModes={"基础快测","仅镜头与拉焦","仅 RAW 曝光","1080p30 SDR","4K30 SDR","4K60 SDR","4K30 HLG","1080p25 SDR","1080p50 SDR","4K24 SDR","3× RAW 曝光","3× 4K30 SDR","1080p30 HLG",
        "长焦与电影复测","长焦 RAW · ID 3","超广 RAW · ID 4","长焦 4K30 · ID 3","4K60 手动 8 ms","1080p60 SDR","4K24 HLG","超广 4K30 · ID 4","主摄 + 超广角 · 完整测试"};
    static final int EV=22+PairTrial.specs.length;
    static final int LOG=EV+2;
    static final String[] modes=Arrays.copyOf(baseModes,LOG+23);
    static{String[] ext={"Log 双路线 · 完整测试","Log 曲线 · 10 位灰阶","HLG10 转 Log · 4K30","HLG10 转 Log · 4K24","连续 RAW · 吞吐基准","连续 RAW 转 Log · 4K30","连续 RAW 转 Log · 4K24","连续 RAW 转 Log · 4K15","HLG10 码流核对 · 离线转 Log","RAW · 录像模板","RAW · 六请求连发","RAW · 附加预览","RAW · 录像预览连发","RAW · 加深队列连发","RAW · 交替 15 帧","RAW · 指定物理主摄","RAW 流程优化 · 七项对照","HLG 转 Log · 30p 15 秒","RAW 加预览 · 30p 15 秒","HLG 转 Log · 24p 15 秒","RAW 加预览 · 24p 15 秒","Log · 4K24/30 每组 15 秒","RAW → S-Log3 · 4K30 30 秒"};
        System.arraycopy(ext,0,modes,LOG,ext.length);}
    static{for(int i=22;i<EV;i++)modes[i]=PairTrial.specs[i-22].name();modes[EV]="双摄曝光 · 主摄正常 / 超广 −2 EV";modes[EV+1]="分时验证 · 主摄自动 / 超广短曝";}
    boolean foreground;int[] queued;
    int dp(int x){return Math.round(x*getResources().getDisplayMetrics().density);}
    GradientDrawable bg(int color,int radius){
        GradientDrawable g=new GradientDrawable();g.setColor(color);g.setCornerRadius(dp(radius));return g;
    }
    LinearLayout stack(LinearLayout parent,boolean card){
        LinearLayout l=new LinearLayout(this);l.setOrientation(LinearLayout.VERTICAL);
        if(card){l.setPadding(dp(16),dp(12),dp(16),dp(13));l.setBackground(bg(PANEL,17));}
        if(parent!=null){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);
            p.topMargin=dp(card?10:0);parent.addView(l,p);}
        return l;
    }
    TextView label(LinearLayout parent,String content,int size,int color,boolean bold){
        TextView t=new TextView(this);t.setText(content);t.setTextColor(color);t.setTextSize(size);
        t.setPadding(0,dp(4),0,dp(4));t.setLineSpacing(dp(2),1);
        if(bold)t.setTypeface(Typeface.DEFAULT,Typeface.BOLD);
        parent.addView(t,new LinearLayout.LayoutParams(-1,-2));return t;
    }
    Button button(LinearLayout parent,String text,boolean primary,View.OnClickListener listener){
        Button b=new Button(this);b.setAllCaps(false);b.setText(text);b.setTextSize(primary?17:15);
        b.setTextColor(primary?BG:FG);b.setBackground(bg(primary?GREEN:0xff25394b,14));
        b.setMinHeight(dp(primary?54:46));b.setPadding(dp(10),dp(9),dp(10),dp(9));
        b.setOnClickListener(listener);
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=dp(9);
        parent.addView(b,p);return b;
    }
    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        callbacks.start();events=new Handler(callbacks.getLooper());
        file=new AtomicFile(new File(getFilesDir(),"report.json"));
        ScrollView scroll=new ScrollView(this);scroll.setBackgroundColor(BG);scroll.setFillViewport(true);
        if(Build.VERSION.SDK_INT>=30){
            getWindow().setDecorFitsSystemWindows(false);
            scroll.setOnApplyWindowInsetsListener((v,i)->{
                android.graphics.Insets bars=i.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
                v.setPadding(bars.left,bars.top,bars.right,bars.bottom);return i;});
        }
        box=stack(null,false);scroll.addView(box);box.setPadding(dp(19),dp(14),dp(19),dp(30));
        label(box,"CAMERA  /  1.6.0     ·     "+Build.MODEL+"    Android "+Build.VERSION.RELEASE,12,GREEN,true);
        label(box,"镜头实验室",27,FG,true);
        status=label(box,"检测 Camera2 与视频编码能力",15,DIM,false);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.GONE);box.addView(progress,new LinearLayout.LayoutParams(-1,dp(9)));
        select=button(box,"选择摄像头",false,v->chooseCamera());
        options=button(box,"方案　"+modes[0]+"　⌄",false,v->chooseMode());
        desc=label(box,"允许相机权限后读取镜头规格。手动测试或授权的 USB 测试仅在前台运行。",14,DIM,false);
        action=button(box,"授权并读取规格",true,v->{
            if(busy){if(ready){cancel.set(true);status.setText("正在停止，保留已完成的结果…");}return;}
            if(!hasCamera()){requestPermissions(new String[]{Manifest.permission.CAMERA},1);return;}
            if(!ready)scan();else runTests();
        });
        export=button(box,"导出 JSON 报告",false,v->{
            Intent create=new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/json")
                .addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"Camera-"+Build.MODEL+"-"+System.currentTimeMillis()+".json");
            try{startActivityForResult(create,2);}catch(Exception e){status.setText("无法打开文件选择器");}
        });
        label(box,"仅本机分析 · 不联网、不录音、不存实拍画面，保留测试灰阶",12,DIM,false);
        results=stack(box,false);info=stack(box,false);
        setContentView(scroll);controls();
        // Only an authorized ADB debugging session can place a fresh, one-use run request
        // in the app's private directory. An external launch intent cannot start capture.
        File job=new File(getFilesDir(),"dual.test");
        if(job.exists()){
            long age=System.currentTimeMillis()-job.lastModified();
            if(job.delete()&&age>=0&&age<60000)queued=PairTrial.matrix;
        }
        File ev=new File(getFilesDir(),"exposure.test");
        if(ev.exists()){
            long dt=System.currentTimeMillis()-ev.lastModified();
            if(ev.delete()&&dt>=0&&dt<60000)queued=new int[]{EV};
        }
        File alt=new File(getFilesDir(),"alternate.test");
        if(alt.exists()){
            long dt=System.currentTimeMillis()-alt.lastModified();
            if(alt.delete()&&dt>=0&&dt<60000)queued=new int[]{EV+1};
        }
        File log=new File(getFilesDir(),"log.test");
        long ageLog=System.currentTimeMillis()-log.lastModified();
        if(log.exists()&&log.delete()&&ageLog>=0&&ageLog<120000)queued=new int[]{LOG};
        File more=new File(getFilesDir(),"rawPlus.test");
        long ageMore=System.currentTimeMillis()-more.lastModified();
        if(more.exists()&&more.delete()&&ageMore>=0&&ageMore<120000)queued=new int[]{LOG+16};
        File longer=new File(getFilesDir(),"longLog.test");
        long ageLong=System.currentTimeMillis()-longer.lastModified();
        if(longer.exists()&&longer.delete()&&ageLong>=0&&ageLong<120000)queued=new int[]{LOG+21};
        File sony=new File(getFilesDir(),"slog3.test");
        long ageSony=System.currentTimeMillis()-sony.lastModified();
        if(sony.exists()&&sony.delete()&&ageSony>=0&&ageSony<120000)queued=new int[]{LOG+22};
        if(hasCamera())scan();else requestPermissions(new String[]{Manifest.permission.CAMERA},1);
    }
    boolean hasCamera(){return checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED;}
    @Override public void onRequestPermissionsResult(int code,String[] p,int[] grant){
        super.onRequestPermissionsResult(code,p,grant);
        if(hasCamera()){if(!ready&&!busy)scan();}
        else{status.setText("缺少相机权限，可在应用权限中开启");controls();}
    }
    void controls(){
        boolean pick=ready&&!ids.isEmpty();
        for(Button b:new Button[]{select,options}){
            b.setVisibility(pick?View.VISIBLE:View.GONE);b.setEnabled(!busy);b.setAlpha(busy?.65f:1f);
        }
        action.setEnabled(!busy||ready);
        action.setText(busy?(ready?"停止测试":"正在读取…"):(pick?"开始实测":(hasCamera()?"重新检测":"授权并读取规格")));
        export.setVisibility(saved.isEmpty()?View.GONE:View.VISIBLE);export.setEnabled(!busy);
        export.setAlpha(busy?.5f:1f);progress.setVisibility(busy?View.VISIBLE:View.GONE);
        if(pick){select.setText(names.get(selected)+"　⌄");options.setText("方案　"+modes[mode]+"　⌄");
            desc.setText(mode==LOG+22?"主摄 1× · GPU 转 S-Log3 与 S-Gamut3.Cine，4K30 10 位硬编。保持前台 30 秒，仅保留测量结果。":mode>=LOG+17?"主摄 1× · 每项 15 秒，RAW 同步启用 640×480 预览流。仅统计，不保存实拍。":mode>=LOG?"主摄 1× · 10 位曲线、HLG 和连续 RAW。请保持前台，不遮挡镜头。仅留统计数据与合成灰阶。":mode==EV+1?"比较主摄自动、超广短曝光及分时补偿，约 35 秒。保持手机稳定并对准有明暗差异的场景。":mode==EV?"同时编码两路 4K HEVC，在同一会话中核对独立曝光、共用手动曝光与分时曝光。请固定机位，避免遮挡镜头，约 45 秒。":mode==21?"同一请求采集主摄与超广角，互换快门和 ISO，测量两路曝光时差、尺寸与帧率。请将手机对准稳定光照的物体并保持前台，约 3 分钟。":mode>21?"双路采集 · 主摄与超广角。短测期间保持应用在前台。":mode==0?"请朝向光线充足的远景并保持稳定。依次检测 1× / 3×、拉焦、RAW 和四组录像，约 20～45 秒。":mode==13?"请保持对准明亮远景。将指定物理长焦和超广角，比较 3×，测试 24p、60p。约 40 秒，全程保持应用在前台。":"保持手机稳定和屏幕常亮。编码测试使用单路视频流，每组约 3 秒。");}
    }
    void chooseCamera(){new AlertDialog.Builder(this).setTitle("可独立打开的相机")
        .setItems(names.toArray(new String[0]),(d,i)->{selected=i;controls();}).show();}
    void chooseMode(){new AlertDialog.Builder(this).setTitle("选择测试方案")
        .setItems(modes,(d,i)->{mode=i;controls();}).show();}
    static String error(Throwable e){return e.getClass().getSimpleName()+" · "+String.valueOf(e.getMessage());}
    static String dir(JSONObject c){String f=c.optString("facing");return f.equals("back")?"后置":f.equals("front")?"前置":"其他";}
    void ui(Runnable r){runOnUiThread(()->{if(!isFinishing()&&!isDestroyed())r.run();});}
    void scan(){
        busy=true;status.setText("正在读取系统公开的镜头与编码规格…");controls();
        worker.execute(()->{try{
            JSONObject cam=CameraReport.collect(this);
            JSONObject enc=EncoderReport.collect();
            runs=new JSONArray();
            try{JSONObject prev=new JSONObject(new String(file.readFully(),StandardCharsets.UTF_8));
                if(Build.DISPLAY.equals(prev.optString("firmware"))&&prev.optJSONArray("trials")!=null)runs=prev.getJSONArray("trials");
            }catch(Exception ignored){}
            report=new JSONObject().put("version",5).put("firmware",Build.DISPLAY)
                .put("camera",cam).put("encoding",enc).put("trials",runs);
            try {report.put("dualCapabilities",PairTrial.capabilities(getSystemService(CameraManager.class).getCameraCharacteristics("0")));}catch(Exception ignored){}
            persist();JSONArray list=cam.getJSONArray("cameras");
            ui(()->{busy=false;ready=true;ids.clear();names.clear();info.removeAllViews();
                int best=-1;
                label(info,"系统声明",19,FG,true);
                for(int i=0;i<list.length();i++){
                    JSONObject c=list.optJSONObject(i);String id=c.optString("id");
                    boolean standalone=c.optBoolean("standalone");
                    String name=dir(c)+"  ID "+id+"   ·   "+(c.optBoolean("logical")?"逻辑多摄":standalone?"独立相机":"物理子镜头");
                    if(standalone){
                        int score=(dir(c).equals("后置")?100:0)+(id.equals("0")?12:0)+(c.optBoolean("logical")?8:0);
                        if(score>best){selected=ids.size();best=score;}ids.add(id);names.add(name);
                    }
                    LinearLayout card=stack(info,true);
                    label(card,name+"   /   "+c.optString("level"),15,FG,true);
                    if(c.has("error"))label(card,c.optString("error"),13,GOLD,false);
                    label(card,"焦距 "+c.optString("focalLengths")+" mm    光圈 "+c.optString("apertures"),14,DIM,false);
                    label(card,"ISO "+c.optString("iso","—")+"    RAW "+c.optString("rawMax","—"),14,DIM,false);
                    String tags="";
                    String[] keys={"manualSensor","manualFocus","ois","video4k","hlg10","depth"};
                    String[] labels={"手动曝光","手动对焦","OIS","4K","HLG10","深度"};
                    for(int k=0;k<keys.length;k++)if(c.optBoolean(keys[k]))tags+=labels[k]+"  ";
                    if(!tags.isEmpty())label(card,tags.trim(),13,GREEN,true);
                }
                label(info,"编码器声明　HEVC Main10 "+(enc.optBoolean("hevcMain10")?"✓":"—")+"　HEVC 4K60 "+(enc.optBoolean("hevc4k60")?"✓":"—"),13,DIM,false);
                label(info,"两项独立统计。实际可用性以对应拍摄组合的实测为准。",13,DIM,false);
                if(ids.isEmpty()){ready=false;status.setText("未发现独立相机，请确认系统相机开关");}
                else status.setText(ids.size()+" 个可独立打开的相机，含子镜头共 "+list.length()+" 个 ID");
                if("V2458A".equals(Build.MODEL))mode=(queued==PairTrial.matrix?21:queued==null?LOG+22:queued[0]);
                JSONObject dc=report.optJSONObject("dualCapabilities");
                if(dc!=null)label(info,"双摄同步 "+dc.optString("syncType")+"  ·  逐镜头快门声明 "+(dc.optBoolean("exposureOverride")?"有":"无"),13,GREEN,false);
                for(int i=Math.max(0,runs.length()-16);i<runs.length();i++)showResult(runs.optJSONObject(i));
                controls();
                if(queued!=null&&ready&&(mode==21||mode>=EV)&&ids.get(selected).equals("0")){
                    final int autoMode=mode;
                    status.setText("USB 已请求相机测试，3 秒后开始");
                    box.postDelayed(()->{
                        if(queued!=null&&foreground&&hasWindowFocus()&&!busy&&mode==autoMode&&hasCamera()&&ids.get(selected).equals("0")){
                            runTests();
                        }else if(queued!=null){queued=null;if(!busy)status.setText("等待你点按开始实测");}
                    },3000);
                }
            });
        }catch(Exception e){ui(()->{busy=false;ready=false;status.setText("读取失败　"+error(e));controls();});}});
    }
    void persist() throws Exception{
        report.put("updatedEpochMs",System.currentTimeMillis());
        String json=report.toString();
        FileOutputStream s=file.startWrite();
        try{s.write(json.getBytes(StandardCharsets.UTF_8));file.finishWrite(s);saved=json;}
        catch(Exception e){file.failWrite(s);throw e;}
    }
    void showResult(JSONObject t){
        if(t==null)return;
        LinearLayout card=stack(null,false);card.setPadding(dp(15),dp(10),dp(15),dp(10));card.setBackground(bg(PANEL,16));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=dp(9);results.addView(card,0,p);
        String s=t.optString("status");boolean ok=s.equals("ok");
        boolean under=ok&&t.has("measuredFps")&&Math.abs(t.optDouble("measuredFps")-t.optDouble("requestedFps"))>.04*t.optDouble("requestedFps");
        under|=s.equals("slow");
        label(card,t.optString("name")+"   ·   ID "+t.optString("cameraId")+"   /   "+(s.equals("blank")?"画面异常":s.equals("decodeError")?"解码未确认":under?"帧率未达标":t.optBoolean("exposureWarning")?"曝光未符":ok?"已测":s.equals("unverified")?"镜头待确认":s.equals("unsupported")?"未开放":s.equals("cancelled")?"已停":"未通过"),14,ok&&!under&&!t.optBoolean("exposureWarning")?GREEN:GOLD,true);
        label(card,t.optString("summary","没有返回测量结果"),14,FG,false);
        JSONArray w=t.optJSONArray("warnings");if(w!=null&&w.length()>0)label(card,w.optString(0),13,GOLD,false);
    }
    void runTests(){
        if(ids.isEmpty()){scan();return;}
        final String id=ids.get(selected);
        int[] tasks=mode==LOG+21?new int[]{LOG+17,LOG+18,LOG+19,LOG+20}:mode==LOG+16?new int[]{LOG+9,LOG+10,LOG+11,LOG+12,LOG+13,LOG+14,LOG+15}:mode==LOG?new int[]{LOG+1,LOG+2,LOG+3,LOG+4,LOG+5,LOG+6,LOG+7,LOG+8}:mode==21?(queued==null?PairTrial.matrix:queued):mode==0?new int[]{1,2,3,4,5,6}:mode==13?new int[]{14,15,16,20,11,9,19,18,17}:new int[]{mode};
        queued=null;
        if(mode==21)PairTrial.resetRoutes();
        long batch=System.currentTimeMillis();final JSONArray logTrials=new JSONArray();
        busy=true;cancel.set(false);progress.setMax(tasks.length);progress.setProgress(0);controls();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);results.removeAllViews();
        worker.execute(()->{
            String end="测试结束，详细数据已写入本机报告";
            try{
                CameraManager manager=getSystemService(CameraManager.class);
                CameraCharacteristics info=manager.getCameraCharacteristics(id);
                for(int i=0;i<tasks.length&&!cancel.get();i++){
                    final int pos=i+1, task=tasks[i];
                    ui(()->status.setText(pos+" / "+tasks.length+"　"+modes[task]+"　正在实测"));
                    JSONObject t;
                    try{t=measure(manager,id,info,task);}
                    catch(Exception e){t=new JSONObject().put("status",cancel.get()?"cancelled":"error").put("summary",error(e));}
                    t.put("name",modes[task]).put("cameraId",id).put("epochMs",System.currentTimeMillis()).put("appVersion","1.6.0");
                    if(task>=22)t.put("dual",task<LOG).put("batch",batch).put("index",pos).put("total",tasks.length).put("taskId",task);
                    runs.put(t);while(runs.length()>100)runs.remove(0);
                    persist();
                    if(task>LOG){
                        logTrials.put(t);
                        AtomicFile logFile=new AtomicFile(new File(getFilesDir(),task==LOG+22?"slog3.json":"log.json"));
                        FileOutputStream out=logFile.startWrite();
                        try{out.write(logTrials.toString().getBytes(StandardCharsets.UTF_8));logFile.finishWrite(out);}
                        catch(Exception e){logFile.failWrite(out);throw e;}
                    }else if(task>=EV){
                        try(FileOutputStream stream=openFileOutput("exposure.json",MODE_PRIVATE)){
                            stream.write(t.toString().getBytes(StandardCharsets.UTF_8));}
                    }
                    if(task>=22){
                        try(FileOutputStream stream=openFileOutput("progress.json",MODE_PRIVATE)){
                            stream.write(new JSONObject().put("batch",batch).put("step",pos).put("total",tasks.length)
                                .put("status",t.optString("status")).put("label",modes[task]).put("summary",t.optString("summary")).toString().getBytes(StandardCharsets.UTF_8));}
                    }
                    final JSONObject done=t;ui(()->{showResult(done);progress.setProgress(task>=EV&&task<LOG?progress.getMax():pos);});
                }
                if(cancel.get())end="已停止，完成的结果已保留";
            }catch(Exception e){end="测试中断　"+error(e);}
            String message=end;ui(()->{busy=false;status.setText(message);
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);controls();});
        });
    }
    @SuppressWarnings("MissingPermission")
    JSONObject measure(CameraManager manager,String id,CameraCharacteristics info,int task)throws Exception{
        CountDownLatch open=new CountDownLatch(1),closed=new CountDownLatch(1);
        AtomicReference<CameraDevice> camera=new AtomicReference<>();
        AtomicReference<String> why=new AtomicReference<>("开启相机超时");
        AtomicBoolean abandoned=new AtomicBoolean();
        manager.openCamera(id,new CameraDevice.StateCallback(){
            public void onOpened(CameraDevice d){camera.set(d);if(abandoned.get())d.close();open.countDown();}
            public void onDisconnected(CameraDevice d){why.set("相机连接中断");d.close();open.countDown();}
            public void onError(CameraDevice d,int reason){why.set("Camera2 错误 "+reason);d.close();open.countDown();}
            public void onClosed(CameraDevice d){closed.countDown();}
        },events);
        try{
            long until=SystemClock.elapsedRealtime()+4500;
            while(!open.await(80,TimeUnit.MILLISECONDS)&&!cancel.get()&&SystemClock.elapsedRealtime()<until){}
            if(cancel.get())throw new CancellationException();
            CameraDevice d=camera.get();if(d==null)throw new IOException(why.get());
            if(task>LOG){
                if(!"0".equals(id))throw new IOException("请选择后置相机 ID 0");
                if(task==LOG+22)return SLogTrial.run(this,d,info,events,cancel);
                return LogTest.run(this,d,info,events,cancel,task-LOG-1);
            }
            if(task>=EV){
                if(!"0".equals(id)||!"V2458A".equals(Build.MODEL)||Build.VERSION.SDK_INT<33)throw new IOException("此测试适用 X200s 后置 ID 0");
                return EvTrial.test(manager,d,info,events,cancel,task>EV,(step,total,title)->{
                    ui(()->{progress.setMax(total);progress.setProgress(step-1);status.setText(step+" / "+total+"　"+title);});
                });
            }
            if(task>=22)return PairTrial.run(d,info,PairTrial.specs[task-22],events,cancel);
            if(task==1)return LensTrial.run(d,info,events,cancel);
            if(task==2||task==10)return RawTrial.run(d,info,task==10?3f:1f,events,cancel);
            String pinned=(task==14||task==16)?"3":(task==15||task==20)?"4":null;
            if(pinned!=null){
                if(Build.VERSION.SDK_INT<29||!info.getPhysicalCameraIds().contains(pinned))
                    return new JSONObject().put("status","unsupported").put("summary","该相机没有公开物理 ID "+pinned);
                if(task==14||task==15)return RawTrial.run(d,manager.getCameraCharacteristics(pinned),1f,events,cancel,pinned);
            }
            boolean fullHD=task==3||task==7||task==8||task==12||task==18;
            int fps=(task==5||task==17||task==18)?60:task==7?25:task==8?50:(task==9||task==19)?24:30;
            return VideoTrial.run(d,info,fullHD?1920:3840,fullHD?1080:2160,fps,task==6||task==12||task==19,task==11?3f:1f,events,cancel,pinned,task==17);
        }finally{
            abandoned.set(true);CameraDevice d=camera.get();
            if(d!=null){d.close();closed.await(900,TimeUnit.MILLISECONDS);}
        }
    }
    @Override protected void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(code!=2||result!=RESULT_OK||data==null||data.getData()==null)return;
        final String copy=saved;
        worker.execute(()->{try(OutputStream out=getContentResolver().openOutputStream(data.getData(),"wt")){
            if(out==null)throw new IOException("无法写入文件");
            out.write(copy.getBytes(StandardCharsets.UTF_8));out.flush();ui(()->status.setText("报告已导出"));
        }catch(Exception e){ui(()->status.setText("导出失败　"+error(e)));}});
    }
    @Override protected void onResume(){super.onResume();foreground=true;}
    @Override protected void onPause(){foreground=false;if(busy&&ready)cancel.set(true);super.onPause();}
    @Override protected void onDestroy(){
        cancel.set(true);worker.execute(()->callbacks.quitSafely());worker.shutdown();super.onDestroy();
    }
}
