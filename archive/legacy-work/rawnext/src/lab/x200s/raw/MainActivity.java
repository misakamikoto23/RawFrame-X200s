package lab.x200s.raw;

import android.app.*;
import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;

public final class MainActivity extends Activity {
    static final int BG=0xff090a0c,WHITE=0xfff8f8f6,SOFT=0xffb3b6be,AMBER=0xffffce69,RED=0xffff444b;
    static final int M=ViewGroup.LayoutParams.MATCH_PARENT,W=ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private LiveView view;
    private FrameLayout monitor;
    private TextView space,timer,guide,ev,info,status,access,speed,mode;
    private View library,grid;
    private ButtonFace shutter;
    private Engine engine;
    private SharedPreferences prefs;
    private OrientationEventListener position;
    private int rate=24,orientation,format;
    private boolean active,showGrid,asked,locked;
    private long noteUntil;private String note="";
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String s,float size,int color,boolean bold){
        TextView t=new TextView(this);t.setText(s);t.setTextColor(color);t.setTextSize(size);
        t.setTypeface(Typeface.create(bold?"sans-serif-medium":"sans-serif",Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);t.setIncludeFontPadding(false);t.setSingleLine(true);
        t.setFontFeatureSettings("tnum");return t;
    }
    private GradientDrawable fill(int color,float radius){
        GradientDrawable g=new GradientDrawable();g.setCornerRadius(dp(radius));g.setColor(color);return g;
    }
    private LinearLayout row(boolean vertical){
        LinearLayout l=new LinearLayout(this);l.setOrientation(vertical?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER);return l;
    }
    private void add(LinearLayout l,View v,int w,int h,float weight){
        l.addView(v,new LinearLayout.LayoutParams(w,h,weight));
    }
    private FrameLayout.LayoutParams place(int w,int h,int g,int margin){
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(w,h,g);int z=dp(margin);
        p.setMargins(z,z,z,z);return p;
    }
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        getWindow().setDecorFitsSystemWindows(false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs=getSharedPreferences("raw",MODE_PRIVATE);
        format=prefs.getInt("format",PixelCodec.PACK);rate=prefs.getInt("fps",24);showGrid=prefs.getBoolean("grid",false);
        LinearLayout root=row(true);root.setBackgroundColor(BG);
        root.setOnApplyWindowInsetsListener((v,in)->{
            Insets p=in.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());
            v.setPadding(p.left,p.top,p.right,p.bottom);return in;
        });
        LinearLayout header=row(false);header.setPadding(dp(17),0,dp(6),0);
        add(root,header,M,dp(53),0);
        View mark=new Glyph(0);add(header,mark,dp(25),dp(28),0);
        TextView logo=text("原帧",17,WHITE,true);logo.setLetterSpacing(.06f);logo.setPadding(dp(7),0,dp(8),0);
        add(header,logo,W,M,0);
        TextView tag=text("RAW",10,BG,true);tag.setLetterSpacing(.05f);tag.setBackground(fill(AMBER,4));
        add(header,tag,dp(35),dp(18),0);
        space=text("可录  --:--",12,SOFT,true);space.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        space.setPadding(0,0,dp(7),0);add(header,space,0,M,1);
        grid=new Glyph(1);grid.setContentDescription("切换九宫格");add(header,grid,dp(48),dp(48),0);
        grid.setOnClickListener(v->{showGrid=!showGrid;view.setGrid(showGrid);grid.invalidate();
            prefs.edit().putBoolean("grid",showGrid).apply();});
        FrameLayout stage=new FrameLayout(this){
            @Override protected void onMeasure(int ws,int hs){
                int width=MeasureSpec.getSize(ws),height=MeasureSpec.getSize(hs);
                int w=Math.min(width,height*3/4);
                if(monitor!=null){
                    monitor.getLayoutParams().width=w;monitor.getLayoutParams().height=w*4/3;
                }
                super.onMeasure(ws,hs);
            }
        };
        add(root,stage,M,0,1);
        monitor=new FrameLayout(this);stage.addView(monitor,place(M,M,Gravity.CENTER,0));
        view=new LiveView(this);view.setGrid(showGrid);
        view.setFocusListener((x,y)->{if(engine!=null)engine.focus(x,y);});
        monitor.addView(view,place(M,M,Gravity.CENTER,0));
        for(int i=0;i<2;i++){
            View fade=new View(this);
            fade.setBackground(new GradientDrawable(i==0?GradientDrawable.Orientation.TOP_BOTTOM:
                GradientDrawable.Orientation.BOTTOM_TOP,new int[]{0x85000000,0x00000000}));
            monitor.addView(fade,place(M,dp(76),i==0?Gravity.TOP:Gravity.BOTTOM,0));
        }
        timer=text("00:00:00",14,WHITE,true);timer.setLetterSpacing(.05f);timer.setBackground(fill(0x96000000,8));
        monitor.addView(timer,place(dp(98),dp(29),Gravity.TOP|Gravity.CENTER_HORIZONTAL,13));
        LinearLayout metrics=row(false);metrics.setPadding(dp(16),0,dp(16),0);
        monitor.addView(metrics,place(M,dp(47),Gravity.BOTTOM,0));
        ev=text("ISO —    1/—",12,WHITE,true);ev.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        ev.setShadowLayer(5,0,1,Color.BLACK);add(metrics,ev,0,M,1);
        TextView lens=text("1× 主摄",12,AMBER,true);lens.setBackground(fill(0x95000000,24));
        add(metrics,lens,dp(65),dp(28),0);
        info=text("4 : 3",12,WHITE,true);info.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        info.setShadowLayer(5,0,1,Color.BLACK);add(metrics,info,0,M,1);
        LinearLayout prompt=row(true);monitor.addView(prompt,place(M,W,Gravity.CENTER,12));
        status=text("",14,SOFT,false);status.setSingleLine(false);status.setMaxLines(4);
        add(prompt,status,M,W,0);access=text("允许使用相机",14,BG,true);access.setBackground(fill(AMBER,25));
        access.setOnClickListener(v->retry());access.setVisibility(View.GONE);
        LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(dp(160),dp(46));ap.topMargin=dp(18);
        prompt.addView(access,ap);
        LinearLayout foot=row(true);add(root,foot,M,dp(170),0);
        mode=text("CinemaDNG   /   4096 × 3072",13,AMBER,true);
        mode.setOnClickListener(v->formats());mode.setLetterSpacing(.02f);add(foot,mode,M,dp(40),0);
        LinearLayout controls=row(false);add(foot,controls,M,dp(84),0);
        LinearLayout list=row(true);add(list,new Glyph(2),dp(35),dp(32),0);
        add(list,text("素材",11,SOFT,false),W,dp(21),0);
        library=list;library.setContentDescription("录制素材");library.setOnClickListener(v->library());
        add(controls,list,0,M,1);
        shutter=new ButtonFace();shutter.setContentDescription("开始录制");
        shutter.setOnClickListener(v->record(false));
        shutter.setOnLongClickListener(v->{if(engine!=null&&engine.take==null)record(true);return true;});
        add(controls,shutter,dp(84),dp(84),0);
        LinearLayout choice=row(true);speed=text(rate+"",18,WHITE,true);
        add(choice,speed,W,dp(32),0);add(choice,text("FPS  ﹀",10,SOFT,true),W,dp(21),0);
        choice.setContentDescription("选择目标帧率");choice.setOnClickListener(v->rates());
        add(controls,choice,0,M,1);
        guide=text("轻触录制  ·  长按试拍 2 秒",12,SOFT,false);
        add(foot,guide,M,dp(40),0);
        setContentView(root);
        position=new OrientationEventListener(this){
            @Override public void onOrientationChanged(int d){
                if(d<0)return;
                int o=((d+45)/90*90)%360;
                if(Math.abs((d-o+540)%360-180)<32)orientation=o;
            }
        };
    }
    private boolean permission(){return checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED;}
    private void retry(){
        if(!permission()){
            if(asked&&!shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)){
                startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:"+getPackageName())));return;
            }
            asked=true;requestPermissions(new String[]{Manifest.permission.CAMERA},2);return;
        }
        detach();open();
    }
    @Override public void onRequestPermissionsResult(int code,String[] p,int[] granted){
        super.onRequestPermissionsResult(code,p,granted);if(active)open();
    }
    private void open(){
        if(engine!=null||!active||!permission())return;
        engine=new Engine(this,view,s->ui.post(()->{if(active)show(s);}),rate);
    }
    @Override protected void onResume(){
        super.onResume();active=true;position.enable();open();ui.removeCallbacks(update);update.run();
    }
    private void detach(){
        Engine e=engine;engine=null;if(e!=null)e.close();view.clearFrame();
    }
    @Override protected void onPause(){
        active=false;position.disable();ui.removeCallbacks(update);detach();super.onPause();
    }
    @Override public void onBackPressed(){
        if(engine!=null&&engine.take!=null)engine.stop();else super.onBackPressed();
    }
    private void show(String msg){
        note=msg;noteUntil=SystemClock.elapsedRealtime()+4500;locked=false;
    }
    private void record(boolean trial){
        Engine e=engine;
        if(e==null||!e.error.isEmpty()){retry();return;}
        if(locked||e.saving||!e.ready)return;
        locked=true;ui.postDelayed(()->locked=false,270);
        if(e.take!=null){e.stop();return;}
        noteUntil=0;e.record(orientation,trial,format,false);
    }
    private static String clock(long seconds){
        return String.format(Locale.US,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60);
    }
    private final Runnable update=new Runnable(){
        @Override public void run(){
            if(!active)return;
            Engine e=engine;Take t=e==null?null:e.take;boolean rec=t!=null;
            boolean busy=e!=null&&e.saving;
            boolean go=e!=null&&e.ready&&!busy;
            long now=SystemClock.elapsedRealtime();
            String err=e==null?"":e.error;
            boolean allow=permission();
            String state=!allow?"允许相机权限后即可取景\n仅在按下录制键后保存素材":
                !err.isEmpty()?err:(!go&&!busy?"正在打开主摄…":"");
            if(!state.contentEquals(status.getText()))status.setText(state);
            status.setVisibility(state.isEmpty()?View.GONE:View.VISIBLE);
            access.setVisibility(!allow||!err.isEmpty()?View.VISIBLE:View.GONE);
            access.setText(!allow?"允许使用相机":"重试");
            shutter.state(rec,go);
            library.setEnabled(!rec&&!busy);library.setAlpha(rec||busy?.38f:1);
            ((View)speed.getParent()).setEnabled(!rec&&!busy);speed.setText(String.valueOf(rate));
            String time=clock(rec?Math.max(0,now-e.started)/1000:0);
            if(!time.contentEquals(timer.getText()))timer.setText(time);
            if(timer.isSelected()!=rec){
                timer.setSelected(rec);timer.setBackground(fill(rec?0xffd72c39:0x96000000,8));
            }
            long est=budget();
            if(rec&&t.saved>2&&format==PixelCodec.JPEG)est=Math.max(1,t.bytesTotal/t.saved);
            long left=e==null?0:Math.max(0,e.free-Take.RESERVE)/est/rate;
            space.setText(e==null||e.free<=0?"可录  --:--":String.format(Locale.CHINA,"可录约 %02d:%02d",left/60,left%60));
            if(go&&e.exposure>0)ev.setText("ISO "+e.iso+"    1/"+Math.round(1e9/e.exposure));
            else ev.setText("ISO —    1/—");
            info.setText(rec?t.saved+" 帧":"4 : 3");
            mode.setText(rec?String.format(Locale.US,"%.1f fps   /   %.2f GiB",t.rate,t.bytesTotal/1073741824.0)
                :"CinemaDNG   /   "+PixelCodec.LABELS[format]+"  ▾");
            String line=busy?"正在完成写入…":rec?(t.bench?"30 秒写盘测速 · 测试帧自动清理":t.gaps>0?"帧间隔异常 · 建议降低帧率":"正在录制  ·  轻触停止"):
                    now<noteUntil?note:"轻触录制  ·  长按试拍 2 秒";
            guide.setText(line);guide.setTextColor(rec?AMBER:SOFT);
            ui.postDelayed(this,rec?110:240);
        }
    };
    private long budget(){
        return format==PixelCodec.ORIGINAL?CinemaDng.BYTES:PixelCodec.PACKED+CinemaDng.HEADER;
    }
    private void formats(){
        if(engine!=null&&(engine.take!=null||engine.saving))return;
        new AlertDialog.Builder(this).setTitle("CinemaDNG  ·  4096 × 3072")
            .setSingleChoiceItems(new String[]{"原始 16 位存储     24 MiB / 帧","紧凑 10 位      15 MiB / 帧","无损 JPEG      大小随画面变化"},format,
            (dlg,i)->{format=i;prefs.edit().putInt("format",i).apply();dlg.dismiss();})
            .setNegativeButton("取消",null)
            .setNeutralButton("写盘测速",(d,which)->{
                if(engine==null||!engine.ready){show("主摄尚未就绪");return;}
                new AlertDialog.Builder(this).setTitle(PixelCodec.LABELS[format]+"  ·  "+rate+" fps")
                    .setMessage("前台连续拍摄 30 秒。测试帧写入并同步到存储后自动清理，只保留时间表和测速报告。原有素材不受影响。")
                    .setPositiveButton("开始测速",(q,a)->{
                        if(engine!=null&&engine.ready&&engine.take==null&&!engine.saving){
                            noteUntil=0;engine.record(orientation,false,format,true);
                        }
                    }).setNegativeButton("取消",null).show();
            }).show();
    }
    private String rateText(int n){
        return n+" fps     "+(format==PixelCodec.JPEG?"随画面变化":"约 "+(budget()*n/1048576)+" MiB / 秒");
    }
    private void rates(){
        if(engine!=null&&(engine.take!=null||engine.saving))return;
        new AlertDialog.Builder(this).setTitle("目标帧率")
            .setSingleChoiceItems(new String[]{rateText(24),rateText(30)},rate==24?0:1,
            (dlg,i)->{
                rate=i==0?24:30;prefs.edit().putInt("fps",rate).apply();
                if(engine!=null)engine.changeRate(rate);dlg.dismiss();
            }).setNegativeButton("取消",null).show();
    }
    private void library(){
        if(engine!=null&&(engine.take!=null||engine.saving))return;
        String path="Android/media/"+getPackageName()+"/RawFrame/";
        StringBuilder msg=new StringBuilder("内部存储 / ").append(path).append("\n\n");
        try{
            File[] dirs=Take.root(this).listFiles(f->f.isDirectory()&&f.getName().startsWith("RF_"));
            if(dirs==null||dirs.length==0)msg.append("还没有素材。长按红键可试录 2 秒。\n");
            else{
                Arrays.sort(dirs,Comparator.reverseOrder());
                for(int i=0;i<Math.min(12,dirs.length);i++){
                    File dir=dirs[i];msg.append(dir.getName()).append("\n");
                    try{
                        JSONObject j=new JSONObject(new String(java.nio.file.Files.readAllBytes(
                                new File(dir,"take.json").toPath()),java.nio.charset.StandardCharsets.UTF_8));
                        msg.append(String.format(Locale.CHINA,"%d 帧   ·   %.2f fps   ·   %.2f GiB\n",
                            j.getInt("frames"),j.getDouble("sensorFps"),j.optLong("bytesTotal",j.getLong("frames")*CinemaDng.BYTES)/1073741824.0));
                        if(j.has("codec"))msg.append(PixelCodec.LABELS[j.optInt("codec")]).append(j.optInt("fallbacks")>0?" · 部分原始位深\n":"\n");
                        if(j.optInt("longIntervals")+j.optInt("skipped")>0)msg.append("有采集间断\n");
                        if(!j.optString("note").isEmpty())msg.append(j.optString("note")).append("\n");
                    }catch(Exception e){msg.append("未完成或缺少摘要\n");}
                    msg.append("\n");
                }
            }
        }catch(Exception ex){msg.append("无法读取目录\n");}
        msg.append("用 USB 整段复制到电脑，按 DNG 序列导入。素材不显示在相册，卸载或清除数据前请先备份。");
        new AlertDialog.Builder(this).setTitle("最近素材").setMessage(msg)
            .setNeutralButton("复制路径",(d,i)->getSystemService(ClipboardManager.class).setPrimaryClip(
                ClipData.newPlainText("原帧 RAW",path))).setPositiveButton("完成",null).show();
    }
    private final class ButtonFace extends View{
        boolean rec,can;
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        ButtonFace(){super(MainActivity.this);}
        void state(boolean r,boolean c){
            if(rec==r&&can==c)return;rec=r;can=c;
            setContentDescription(r?"停止录制":"开始录制，长按试拍两秒");invalidate();
        }
        @Override protected void onDraw(Canvas c){
            float h=getWidth()*.5f;c.translate(h,h);
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(3));paint.setColor(can?WHITE:0xff65676e);
            c.drawCircle(0,0,dp(37),paint);paint.setStyle(Paint.Style.FILL);paint.setColor(can?RED:0xff783034);
            if(rec)c.drawRoundRect(-dp(15),-dp(15),dp(15),dp(15),dp(5),dp(5),paint);
            else c.drawCircle(0,0,dp(isPressed()?28:31),paint);
        }
        @Override protected void drawableStateChanged(){super.drawableStateChanged();invalidate();}
    }
    private final class Glyph extends View{
        final int kind;final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        Glyph(int kind){super(MainActivity.this);this.kind=kind;}
        @Override protected void onDraw(Canvas c){
            c.translate(getWidth()/2f,getHeight()/2f);
            float scale=getResources().getDisplayMetrics().density;c.scale(scale,scale);
            p.setStyle(Paint.Style.STROKE);p.setStrokeCap(Paint.Cap.ROUND);p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(kind==0||kind==1&&showGrid?AMBER:WHITE);p.setStrokeWidth(1.6f);
            if(kind==0){
                for(int i=0;i<4;i++){c.drawLine(-10,-5,-10,-10,p);c.drawLine(-10,-10,-5,-10,p);c.rotate(90);}
                c.drawCircle(0,0,5.2f,p);
            }else if(kind==1){
                p.setStrokeWidth(1.3f);c.drawRoundRect(-10,-10,10,10,2,2,p);
                for(int i=0;i<4;i++){c.drawLine(-3.3f,-10,-3.3f,10,p);c.rotate(90);}
            }else{
                c.drawLine(-7,-12,7,-12,p);c.drawLine(-10,-8,10,-8,p);
                c.drawRoundRect(-12,-4,12,12,3,3,p);
                c.drawLine(-3,2,3,2,p);
            }
        }
    }
}
