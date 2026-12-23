package lab.x200s.duet;

import android.Manifest;
import android.app.*;
import android.content.pm.*;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

public final class MainActivity extends Activity implements SurfaceHolder.Callback {
    private static final int WHITE=0xfff3f5f5,LIME=0xffc5fa80,RED=0xffff5148,SOFT=0xffacb3b9;
    private final ExecutorService worker=Executors.newSingleThreadExecutor();
    private final HandlerThread callbacks=new HandlerThread("duet-camera");
    private Handler events;
    private SurfaceView finder;
    private FrameLayout field;
    private TextView state,elapsed,params,hint,actionLabel,space,notice,gridButton,last;
    private Trigger trigger;
    private Guide guide;
    private boolean foreground,created,running,muxCheck,asked;
    private volatile boolean recording;
    private volatile int generation;
    private int stage;
    private String lastMessage;
    private static final int LOCKED=0,WAIT=1,IDLE=2,RECORD=3,SAVE=4,RETRY=5;
    int dp(int v){return Math.round(v*getResources().getDisplayMetrics().density);}
    GradientDrawable plate(int color,int radius){
        GradientDrawable p=new GradientDrawable();p.setColor(color);p.setCornerRadius(dp(radius));return p;
    }
    TextView label(String s,int color,int size,boolean bold){
        TextView v=new TextView(this);v.setText(s);v.setTextColor(color);v.setTextSize(size);
        v.setGravity(Gravity.CENTER);v.setIncludeFontPadding(false);
        v.setTypeface(Typeface.create("sans-serif",bold?Typeface.BOLD:Typeface.NORMAL));return v;
    }
    void add(FrameLayout parent,View v,int w,int h,int g,int x,int y){
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(w,h,g);
        if((g&Gravity.HORIZONTAL_GRAVITY_MASK)==Gravity.RIGHT)p.rightMargin=dp(x);else p.leftMargin=dp(x);
        if((g&Gravity.VERTICAL_GRAVITY_MASK)==Gravity.BOTTOM)p.bottomMargin=dp(y);else p.topMargin=dp(y);
        parent.addView(v,p);
    }
    class Trigger extends View{
        final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        Trigger(){super(MainActivity.this);setFocusable(true);setClickable(true);}
        @Override protected void onDraw(Canvas c){
            float x=getWidth()/2f,y=getHeight()/2f,r=Math.min(x,y)-dp(4);
            p.setStyle(Paint.Style.STROKE);p.setColor(isEnabled()?WHITE:0xff454b50);p.setStrokeWidth(dp(2));
            c.drawCircle(x,y,r,p);p.setStyle(Paint.Style.FILL);
            p.setColor(!isEnabled()?0xff393e42:stage==RECORD||stage==IDLE?RED:LIME);
            if(stage==RECORD){float a=r*.45f;c.drawRoundRect(x-a,y-a,x+a,y+a,dp(5),dp(5),p);}
            else c.drawCircle(x,y,r-dp(isPressed()?9:5),p);
        }
    }
    class Guide extends View{
        final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        Guide(){super(MainActivity.this);p.setStrokeWidth(1.5f);p.setColor(0x66ffffff);}
        @Override protected void onDraw(Canvas c){
            float w=getWidth(),h=getHeight();
            for(int i=1;i<=2;i++){c.drawLine(w*i/3,0,w*i/3,h,p);c.drawLine(0,h*i/3,w,h*i/3,p);}
        }
    }
    private void layout(){
        Window win=getWindow();win.setDecorFitsSystemWindows(false);
        win.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        FrameLayout root=new FrameLayout(this);root.setBackgroundColor(0xff090b0d);
        root.setOnApplyWindowInsetsListener((v,i)->{
            Insets cuts=i.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout());
            v.setPadding(cuts.left,cuts.top,cuts.right,cuts.bottom);return i;});
        LinearLayout body=new LinearLayout(this);body.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(body,new FrameLayout.LayoutParams(-1,-1));
        FrameLayout area=new FrameLayout(this);body.addView(area,new LinearLayout.LayoutParams(0,-1,1));
        field=new FrameLayout(this);field.setBackgroundColor(0xff0e1012);
        add(area,field,-1,-1,Gravity.CENTER,0,0);
        area.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            int w=Math.min(r-l,(b-t)*16/9),h=w*9/16;
            FrameLayout.LayoutParams p=(FrameLayout.LayoutParams)field.getLayoutParams();
            if(w>0&&h>0&&(p.width!=w||p.height!=h)){p.width=w;p.height=h;field.setLayoutParams(p);}
        });
        finder=new SurfaceView(this);finder.getHolder().setFixedSize(960,540);finder.getHolder().addCallback(this);
        add(field,finder,-1,-1,Gravity.CENTER,0,0);
        guide=new Guide();guide.setVisibility(View.INVISIBLE);add(field,guide,-1,-1,Gravity.CENTER,0,0);
        state=label("准备中",LIME,13,true);state.setPadding(dp(12),0,dp(12),0);state.setBackground(plate(0xbb111518,16));
        add(field,state,-2,dp(30),Gravity.LEFT|Gravity.TOP,14,13);
        elapsed=label("00:00",WHITE,17,true);elapsed.setTypeface(Typeface.MONOSPACE,Typeface.BOLD);
        elapsed.setBackground(plate(0xaa0a0b0c,7));add(field,elapsed,dp(96),dp(31),Gravity.CENTER_HORIZONTAL|Gravity.TOP,0,13);
        TextView badge=label("4K  30   ×2    HEVC",WHITE,12,true);badge.setBackground(plate(0xaa0a0b0c,6));
        add(field,badge,dp(127),dp(30),Gravity.RIGHT|Gravity.TOP,14,13);
        notice=label("",WHITE,15,true);notice.setBackground(plate(0xdd0a0d0f,10));notice.setPadding(dp(17),dp(12),dp(17),dp(12));
        add(field,notice,-2,-2,Gravity.CENTER,0,0);
        LinearLayout readout=new LinearLayout(this);readout.setOrientation(LinearLayout.VERTICAL);
        readout.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,new int[]{0,0xce000000}));
        readout.setPadding(dp(16),dp(15),dp(16),dp(12));
        params=label("主摄  +  超广角",WHITE,14,true);hint=label("独立视频  ·  逐帧参数  ·  无声",SOFT,12,false);
        for(TextView v:new TextView[]{params,hint}){
            v.setShadowLayer(3,0,1,0xff000000);v.setGravity(Gravity.START);v.setPadding(0,dp(3),0,0);readout.addView(v,new LinearLayout.LayoutParams(-1,-2));}
        add(field,readout,-1,-2,Gravity.BOTTOM,0,0);
        FrameLayout rail=new FrameLayout(this);body.addView(rail,new LinearLayout.LayoutParams(dp(114),-1));
        TextView brand=label("D U E T",LIME,14,true);
        add(rail,brand,-1,dp(23),Gravity.TOP,0,13);
        gridButton=label("九宫格",SOFT,13,false);
        gridButton.setBackground(plate(0xff1b2024,18));gridButton.setOnClickListener(v->{
            boolean on=guide.getVisibility()!=View.VISIBLE;guide.setVisibility(on?View.VISIBLE:View.INVISIBLE);
            gridButton.setTextColor(on?LIME:SOFT);});
        add(rail,gridButton,dp(82),dp(36),Gravity.TOP|Gravity.CENTER_HORIZONTAL,0,45);
        LinearLayout buttons=new LinearLayout(this);buttons.setOrientation(LinearLayout.VERTICAL);buttons.setGravity(Gravity.CENTER);
        trigger=new Trigger();trigger.setOnClickListener(v->press());
        actionLabel=label("准备",WHITE,13,true);buttons.addView(trigger,new LinearLayout.LayoutParams(dp(80),dp(80)));
        buttons.addView(actionLabel,new LinearLayout.LayoutParams(-1,dp(25)));
        add(rail,buttons,-1,-2,Gravity.CENTER,0,0);
        last=label("素材信息",WHITE,13,false);last.setBackground(plate(0xff1b2024,18));
        last.setOnClickListener(v->info());add(rail,last,dp(84),dp(37),Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL,0,39);
        space=label("",SOFT,11,false);add(rail,space,-1,dp(24),Gravity.BOTTOM,0,9);
        setContentView(root);refreshSpace();
        WindowInsetsController wc=win.getInsetsController();
        if(wc!=null){wc.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            wc.hide(WindowInsets.Type.systemBars());}
    }
    void refreshSpace(){
        try{space.setText(String.format(Locale.US,"可用 %.1f GB",Recorder.root(this).getUsableSpace()/1e9));}
        catch(Exception e){space.setText("存储不可用");}
    }
    void info(){
        String s=getSharedPreferences("duet",0).getString("last","还没有录制素材");
        new AlertDialog.Builder(this).setTitle("双镜录像  /  1.0.1").setMessage(s+
            "\n\n内部存储 / Android / media / lab.x200s.duet\n每条 Take 文件夹内有两份 MP4、两份逐帧 CSV、原始相机回读和 take.json。\n\n主摄 main　超广角 ultra\n4K30 HEVC · 自动曝光 · 无声\n建议先拍 8–12 秒，尽量固定机位。\n卸载前请先导出素材。").setPositiveButton("知道了",null).show();
    }
    void stage(int next,String status,String info,String note){
        stage=next;state.setText(status);state.setTextColor(next==RECORD?0xffff8175:LIME);
        params.setText(info);hint.setText(note);
        String label=next==IDLE?"开始录制":next==RECORD?"停止录制":next==LOCKED?"启用相机":next==RETRY?"重新连接":next==SAVE?"正在保存":"请稍候";
        actionLabel.setText(label);trigger.setContentDescription(label);
        trigger.setEnabled(next!=WAIT&&next!=SAVE);trigger.invalidate();last.setEnabled(next!=RECORD&&next!=SAVE);
        if(next==IDLE||next==LOCKED||next==WAIT)elapsed.setText("00:00");
    }
    void message(String s){notice.setText(s);notice.setVisibility(s.isEmpty()?View.GONE:View.VISIBLE);}
    boolean permission(){return checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED;}
    void press(){
        if(stage==LOCKED){
            if(!permission()){asked=true;requestPermissions(new String[]{Manifest.permission.CAMERA},4);}
            else startIfReady();
        }else if(stage==IDLE){
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_LOCKED);
            recording=true;
            stage(RECORD,"启动中","正在启动两路 4K 编码","计时开始后请保持机位稳定");
        }else if(stage==RECORD){
            recording=false;stage(SAVE,"保存中","正在封装两路视频","正在核对视频与曝光数据");message("");
        }else if(stage==RETRY){invalidateSession();startIfReady();}
    }
    @Override public void onCreate(Bundle b){
        super.onCreate(b);
        callbacks.start();events=new Handler(callbacks.getLooper());layout();
        File job=new File(getFilesDir(),"mux.test");
        long age=System.currentTimeMillis()-job.lastModified();
        if(job.exists()&&job.delete()&&age>=0&&age<120000){
            muxCheck=true;stage(WAIT,"写入自检","双路 4K 测试图","本次自检不启用相机");message("正在验证 MP4 编码与读取");
            worker.execute(()->{
                try{Recorder.write(new File(getFilesDir(),"mux.json"),MuxTest.run(getCacheDir()));}
                catch(Exception e){try{Recorder.write(new File(getFilesDir(),"mux.json"),new JSONObject().put("error",Recorder.error(e)));}catch(Exception ignored){}}
                runOnUiThread(()->{muxCheck=false;startIfReady();});
            });
        }
    }
    @Override public void onRequestPermissionsResult(int code,String[] p,int[] g){
        super.onRequestPermissionsResult(code,p,g);startIfReady();
    }
    @Override protected void onResume(){super.onResume();foreground=true;startIfReady();}
    @Override protected void onPause(){foreground=false;invalidateSession();super.onPause();}
    @Override protected void onDestroy(){
        invalidateSession();worker.execute(()->callbacks.quitSafely());worker.shutdown();super.onDestroy();
    }
    public void surfaceCreated(SurfaceHolder h){}
    public void surfaceChanged(SurfaceHolder h,int f,int w,int ht){created=true;startIfReady();}
    public void surfaceDestroyed(SurfaceHolder h){created=false;invalidateSession();}
    private void invalidateSession(){generation++;recording=false;running=false;}
    private void ui(int id,Runnable r){runOnUiThread(()->{if(id==generation&&foreground&&!isDestroyed())r.run();});}
    private void startIfReady(){
        if(!foreground||!created||running||muxCheck||isDestroyed())return;
        if(!permission()){
            stage(LOCKED,"等待授权","双镜录像   /   主摄 + 超广角","仅在点按开始录制后保存视频，不录音");
            message("请允许使用相机\n启用后将预览并检查双路帧率");
            if(!asked){asked=true;requestPermissions(new String[]{Manifest.permission.CAMERA},4);}
            return;
        }
        final int id=++generation;
        running=true;recording=false;
        message("正在检查双路相机");stage(WAIT,"准备中","正在连接主摄和超广角","取景自检不保存画面");
        final Surface screen=finder.getHolder().getSurface();
        worker.execute(()->loop(id,screen));
    }
    private void loop(final int id,Surface screen){
        try{
            if(id!=generation)return;
            final boolean[] testing={true};
            Recorder.Monitor monitor=new Recorder.Monitor(){
                public boolean active(){return id==generation&&(testing[0]||recording);}
                public void show(String status,String detail,String numbers,long ms){
                    final boolean test=testing[0];
                    ui(id,()->{
                        if(test){stage(WAIT,status,detail,numbers);return;}
                        if(!recording&&!status.equals("保存中"))return;
                        boolean saving=status.equals("保存中");
                        stage(saving?SAVE:RECORD,status,detail,numbers);
                        message(status.equals("双录中")?"双路录制中 · 本机此模式无实时预览":"");
                        elapsed.setText(String.format(Locale.US,"%02d:%02d",ms/60000,(ms/1000)%60));
                    });
                }
            };
            Recorder recorder=new Recorder(this,events,monitor);
            recorder.test(screen);testing[0]=false;
            while(id==generation){
                try(CameraPipe preview=new CameraPipe(this,events)){
                    preview.start(screen,null,null,null,true);
                    ui(id,()->{
                        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
                        message("");refreshSpace();
                        stage(IDLE,"就绪",lastMessage==null?"主摄  +  超广角   ·   自动曝光":lastMessage,
                           recorder.withView?"双路独立 MP4   /   逐帧 CSV   /   无声":"录像期间将关闭预览   /   无声");});
                    while(id==generation&&!recording){preview.health();Thread.sleep(40);}
                }
                if(id!=generation)return;
                if(!recording)continue;
                final int angle=(90-90*getDisplay().getRotation()+360)%360;
                try{
                    File dest=Recorder.newTake(this);
                    JSONObject reply=recorder.run(screen,dest,angle);
                    JSONObject m=reply.optJSONObject("metadata");int n=m==null?0:m.optInt("pairedWritten");
                    JSONObject ma=reply.optJSONObject("main"),wa=reply.optJSONObject("ultra");
                    boolean ok=reply.optBoolean("usable");
                    boolean texture=ok&&ma.optBoolean("texture")&&wa.optBoolean("texture");
                    boolean all=ok&&m.optInt("mainExposures")==m.optInt("mainFrames")&&m.optInt("ultraExposures")==m.optInt("ultraFrames");
                    lastMessage=ok?"已保存  ·  "+n+" 对帧"+(!all?"  ·  部分曝光缺失":!texture?"  ·  请检查亮度":"  ·  "+dest.getName().substring(14,20)):"请检查  ·  "+reply.optString("problem");
                    getSharedPreferences("duet",0).edit().putString("last",dest.getName()+"\n"+lastMessage+
                        (m==null?"":"\n主摄曝光 "+m.optInt("mainExposures")+" / "+m.optInt("mainFrames")+
                            "　超广角曝光 "+m.optInt("ultraExposures")+" / "+m.optInt("ultraFrames"))).apply();
                }catch(Exception e){lastMessage="保存异常  ·  "+Recorder.error(e);}
                finally{if(id==generation)recording=false;}
            }
        }catch(Exception e){
            ui(id,()->{running=false;recording=false;message("请关闭其他相机应用后重试");
                stage(RETRY,"未就绪",Recorder.error(e),"检查相机权限和可用空间");});
        }
    }
}
