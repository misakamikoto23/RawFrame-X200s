package lab.x200s.raw;

import android.Manifest;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCharacteristics;
import android.os.*;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import static lab.x200s.raw.DeviceCatalog.*;
import static lab.x200s.raw.PortableCamera.*;

/** Deliberately independent of the native codec, DataSpace API 33 and calibrated X200s views. */
public final class PortableActivity extends BackActivity implements TextureView.SurfaceTextureListener,PortableCamera.Hud {
    private static final int BG=0xff090a0c,WHITE=0xfff8f8f6,SOFT=0xffb3b6be,AMBER=0xffffce69,
        RED=0xffff5158,M=ViewGroup.LayoutParams.MATCH_PARENT,W=ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private static final int[] PHOTO_MODES={1,HDR3,-16,-32,-48,-64,8,16,0};
    private DeviceCatalog catalog;
    private SharedPreferences prefs;
    private Lens lens;
    private Output photo;
    private PortableVideo.Option movie;
    private LogProfile curve;
    private TextView speedKey;
    private TextView sceneKey, budget;
    private StabilityRing ring;
    private long freeBytes = -1;
    private final ExecutorService storage = Executors.newSingleThreadExecutor();
    private int speedMode;
    private boolean lowRam;
    private Output logSource;
    private PortableCamera camera;
    private boolean video,active,switching;
    private int state=OPENING,ev,count=1,degrees,bracketStops=1;
    private String status="";
    private long started;
    private TextureView texture;
    private FinderHud guides;
    private ControlTray tray;
    private FocusBox marker;
    private TextView lutKey;
    private boolean lutReady,rawMonitor;
    private int look;
    private String monitorNote="";
    private Size preview;
    private TextView notice,lensKey,mode,format,history,probe,evKey,extra,timer,stillKey,videoKey,help;
    private ButtonFace shutter;
    private OrientationEventListener orientation;
    private final Matrix inverse=new Matrix();
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String s,int sp,int color){
        TextView t=new TextView(this);t.setText(s);t.setTextColor(color);t.setGravity(Gravity.CENTER);
        t.setTextSize(sp);t.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        return t;
    }
    private GradientDrawable pill(int color){
        GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(12));return d;
    }
    private LinearLayout row(LinearLayout parent,int height){
        LinearLayout v=new LinearLayout(this);v.setGravity(Gravity.CENTER);parent.addView(v,M,dp(height));return v;
    }
    private TextView key(LinearLayout parent,String title,float weight,View.OnClickListener on){
        TextView t=text(title,14,WHITE);t.setPadding(dp(3),0,dp(3),0);
        t.setSingleLine();t.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        t.setOnClickListener(on);parent.addView(t,new LinearLayout.LayoutParams(0,M,weight));return t;
    }
    private void toast(String text){Toast.makeText(this,text,Toast.LENGTH_SHORT).show();}
    @Override protected void onCreate(Bundle bundle){
        super.onCreate(bundle);
        catalog=DeviceCatalog.current;
        if(catalog==null||catalog.lenses.isEmpty()){restart();return;}
        android.app.ActivityManager manager=getSystemService(android.app.ActivityManager.class);
        lowRam=manager!=null&&manager.isLowRamDevice();
        prefs=getSharedPreferences(PREF,0);bracketStops=BracketDialog.read(this);
        lens=catalog.lenses.get(0);
        for(Lens c:catalog.lenses)if(c.key.equals(prefs.getString("lens","")))lens=c;
        video=prefs.getBoolean("video",false);chooseDefaults();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);SafeArea.bind(this,root);
        LinearLayout top=row(root,50);
        TextView logo=key(top,"原帧 RAW",1.24f,v->about());logo.setTextColor(WHITE);
        sceneKey=key(top,"场景",.84f,v->scenes());sceneKey.setTextColor(AMBER);
        mode=key(top,"辅助",.8f,v->showGuides());mode.setTextColor(AMBER);
        probe=key(top,"设备检测",1.22f,v->report());
        history=key(top,"历史",.86f,v->startActivity(new Intent(this,HistoryActivity.class)));
        FrameLayout stage=new FrameLayout(this);
        LinearLayout deck=new LinearLayout(this);
        deck.setOrientation(LinearLayout.VERTICAL);
        deck.setGravity(Gravity.CENTER);
        root.addView(new AdaptivePane(stage,deck,false),new LinearLayout.LayoutParams(M,0,1));
        texture=new TextureView(this);stage.addView(texture,M,M);
        texture.setOpaque(false);
        texture.setSurfaceTextureListener(this);
        guides=new FinderHud(this);stage.addView(guides,M,M);
        ring=new StabilityRing(this);stage.addView(ring,M,M);
        marker=new FocusBox();stage.addView(marker,M,M);
        new FinderRotation(texture,this::transform);
        texture.setOnTouchListener((v,e)->{
            if(e.getAction()==MotionEvent.ACTION_UP&&camera!=null&&(state==READY||state==RECORDING)){
                float[] xy={e.getX(),e.getY()};inverse.mapPoints(xy);
                float x=xy[0]/v.getWidth(),y=xy[1]/v.getHeight();
                if(x<0||x>1||y<0||y>1)return true;
                marker.x=e.getX();marker.y=e.getY();
                float[] point=PortableFocus.sensor(x,y,lens.angle,lens.front);
                camera.focus(point[0],point[1]);
            }
            return true;
        });
        timer=text("",15,WHITE);timer.setBackground(pill(0xbb111115));
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(dp(96),dp(33),Gravity.TOP|Gravity.START);
        p.leftMargin=dp(10);p.topMargin=dp(14);stage.addView(timer,p);
        lutKey=text("LUT",13,WHITE);lutKey.setBackground(pill(0xbb111115));
        lutKey.setPadding(dp(9),0,dp(9),0);lutKey.setOnClickListener(v->pickLook());
        lutKey.setOnTouchListener(new QuickAdjust());
        lutKey.setSingleLine();lutKey.setAutoSizeTextTypeUniformWithConfiguration(10,13,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        FrameLayout.LayoutParams chip=new FrameLayout.LayoutParams(dp(116),dp(42),Gravity.TOP|Gravity.END);
        chip.setMargins(0,dp(9),dp(10),0);stage.addView(lutKey,chip);
        notice=text("",14,WHITE);notice.setBackground(pill(0xbb111115));
        notice.setPadding(dp(12),dp(8),dp(12),dp(8));notice.setMaxLines(4);
        FrameLayout.LayoutParams q=new FrameLayout.LayoutParams(W,W,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        q.setMargins(dp(12),0,dp(12),dp(12));stage.addView(notice,q);
        notice.setOnClickListener(v->{
            if(state==ERROR)reopen();
            else if(state==READY)history.performClick();
        });
        LinearLayout parameters=new LinearLayout(this);
        parameters.setOrientation(LinearLayout.VERTICAL);
        tray=new ControlTray(this,parameters,this::updateBack);
        deck.addView(tray,M,dp(100));
        LinearLayout opts=row(parameters,52);
        lensKey=key(opts,"镜头",1.85f,v->lenses());
        evKey=key(opts,"EV",1,v->exposure());
        evKey.setOnTouchListener(new QuickAdjust());
        speedKey=key(opts,"自动",.90f,v->speedOptions());
        extra=key(opts,"单张",1.25f,v->{if(video)profiles();else sequence();});
        extra.setOnTouchListener(new QuickAdjust());
        LinearLayout formatGroup=new LinearLayout(this);
        formatGroup.setOrientation(LinearLayout.VERTICAL);
        formatGroup.setGravity(Gravity.CENTER);
        parameters.addView(formatGroup,M,dp(48));
        format=text("",14,AMBER);
        format.setSingleLine();
        format.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        format.setOnClickListener(v->formats());
        formatGroup.addView(format,new LinearLayout.LayoutParams(M,0,1));
        budget=text("",12,SOFT);
        budget.setSingleLine();
        budget.setBackground(pill(0xff202329));
        budget.setPadding(dp(9),0,dp(9),0);
        budget.setAutoSizeTextTypeUniformWithConfiguration(9,12,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        budget.setOnClickListener(v->formats());
        formatGroup.addView(budget,W,dp(23));
        LinearLayout controls=row(deck,88);
        stillKey=key(controls,"照片",1,v->switchMode(false));
        shutter=new ButtonFace();controls.addView(shutter,dp(90),dp(86));
        shutter.setOnClickListener(v->shoot());
        videoKey=key(controls,"录像",1,v->switchMode(true));
        help=text("",12,SOFT);help.setPadding(dp(6),dp(4),dp(6),dp(4));help.setMinHeight(dp(38));deck.addView(help,M,W);
        orientation=new OrientationEventListener(this){
            @Override public void onOrientationChanged(int a){
                if(a==ORIENTATION_UNKNOWN)return;
                int b=((a+45)/90*90)%360;
                if(Math.abs((a-b+540)%360-180)<32)degrees=b;
            }
        };
        setContentView(root);drawControls();
    }
    private void restart(){startActivity(new Intent(this,StartActivity.class));finish();}
    private void chooseDefaults(){
        speedMode=Math.max(0,Math.min(2,prefs.getInt("burstSpeed:"+lens.key,RawWindow.AUTO)));
        photo=lens.outputs.isEmpty()?null:lens.outputs.get(0);
        for(Output o:lens.outputs)if(o.key().equals(prefs.getString("photo:"+lens.key,"")))photo=o;
        curve=null;
        logSource=lens.logSources.isEmpty()?null:lens.logSources.get(0);
        String mode=prefs.getString("mode:"+lens.key,"SDR");
        if(logSource!=null){
            for(Output o:lens.logSources)if(o.key().equals(prefs.getString("source:"+lens.key,"")))logSource=o;
            for(LogProfile p:LogProfile.values())if(p.name().equals(mode))curve=p;
        }
        selectMovie("HLG10".equals(mode)&&!lens.hlg.isEmpty());
        if(movie==null)video=false;
        if(photo==null)video=true;
        ev=0;count=1;
    }
    private boolean idle(){return state==READY||state==ERROR;}
    private boolean logMonitor(){return video&&curve!=null;}
    private String lookPref(){return logMonitor()?"look:log":video?"look:video":"look:photo";}
    private String lookName(int n){return n==0&&!logMonitor()?"原色":LookCatalog.NAMES[n];}
    private void showLook(){
        boolean canChange=state==READY||state==RECORDING;
        lutKey.setEnabled(canChange);
        lutKey.setText(lutReady?"LUT · "+lookName(look):canChange?"LUT 不可用":"LUT");
        lutKey.setContentDescription(lutReady?lutKey.getText()+" · 可横滑切换":lutKey.getText());
        lutKey.setTextColor(lutReady&&look!=0?AMBER:WHITE);
        lutKey.setAlpha(canChange?1f:.6f);
        if(logMonitor()){
            String source=!lutReady?"相机取景":rawMonitor?"RAW 实时监看":"SDR 模拟监看";
            help.setText(curve.label+" · "+source+" · 保存 Log 灰片");
        }
    }
    private void pickLook(){
        if(camera==null||state!=READY&&state!=RECORDING)return;
        if(!lutReady){toast("当前取景组合无法运行 LUT，可在设备检测中查看");return;}
        int[] order=LookCatalog.ORDER;
        int choice=0;
        String[] labels=new String[order.length];
        for(int j=0;j<order.length;j++){
            labels[j]=lookName(order[j]);if(look==order[j])choice=j;
        }
        String source=logMonitor()?(rawMonitor?"RAW 转 Log":"SDR 模拟 Log"):"SDR 取景";
        tray.choices("LUT · "+source+" · 仅监看",labels,choice,i->applyLook(order[i]));
    }
    private void applyLook(int selected){
        if(camera==null||!lutReady||state!=READY&&state!=RECORDING)return;
        look=selected;
        prefs.edit().putInt(lookPref(),look).apply();
        camera.look(look);
        showLook();
    }
    private void showGuides(){
        int[] flags={FinderHud.GRID,FinderHud.LEVEL,FinderHud.HISTOGRAM,FinderHud.ZEBRA};
        String[] names={"九宫格","双轴水平","直方图","斑马纹 95%"};
        for(int i=0;i<flags.length;i++){
            names[i]+="\n"+(!guides.available(flags[i])?"无传感器":guides.enabled(flags[i])?"已开启":"已关闭");
        }
        tray.choices("取景辅助 · 依据预览亮度，不写入成片",names,-1,
            i->guides.available(flags[i]),i->{
                guides.toggle(flags[i]);
                showGuides();
            });
    }
    @Override public void monitor(PortableCamera source,boolean available,boolean raw,String note){
        ui.post(()->{
            if(!active||source!=camera)return;
            lutReady=available;rawMonitor=raw;
            if(!note.isEmpty()){monitorNote=note;toast(note);}
            showLook();
        });
    }
    @Override public void focus(PortableCamera source,int status,boolean center){
        ui.post(()->{
            if(!active||source!=camera)return;
            if(status==PortableFocus.HIDE){marker.hide();return;}
            if(status==PortableFocus.FIXED||status==PortableFocus.REJECTED){
                marker.hide();toast(status==PortableFocus.FIXED?"该镜头未开放自动对焦":"当前镜头未接受对焦请求");return;
            }
            if(center){marker.x=texture.getWidth()*.5f;marker.y=texture.getHeight()*.5f;}
            marker.show(status,center);
        });
    }
    @Override public void exposureRejected(PortableCamera source,int previous){
        ui.post(()->{
            if(!active||source!=camera)return;
            ev=previous;
            tray.close();
            showEv();
        });
    }
    private final class FocusBox extends View{
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Runnable fade=this::hide;
        float x,y;
        int shade;
        String label;
        FocusBox(){super(PortableActivity.this);setVisibility(GONE);}
        void hide(){removeCallbacks(fade);setVisibility(GONE);}
        void show(int result,boolean center){
            removeCallbacks(fade);
            shade=result==PortableFocus.LOCKED?0xff83edab:result==PortableFocus.SCANNING?AMBER:RED;
            label=(center?"中心 · ":"")+(result==PortableFocus.LOCKED?"已合焦":
                result==PortableFocus.SCANNING?"对焦中":result==PortableFocus.TIMEOUT?"未确认":"未合焦");
            setContentDescription(label);setVisibility(VISIBLE);invalidate();
            if(result!=PortableFocus.SCANNING)postDelayed(fade,result==PortableFocus.LOCKED?3900:1600);
        }
        @Override protected void onDraw(Canvas canvas){
            float a=dp(28);
            paint.setStyle(Paint.Style.STROKE);
            for(int i=0;i<2;i++){
                paint.setStrokeWidth(i==0?dp(3):dp(2));paint.setColor(i==0?0x99000000:shade);
                canvas.drawRoundRect(x-a,y-a,x+a,y+a,dp(6),dp(6),paint);
            }
            paint.setStyle(Paint.Style.FILL);paint.setTextSize(dp(12));paint.setTextAlign(Paint.Align.CENTER);
            float half=paint.measureText(label)*.5f+dp(7);
            float cx=Math.min(getWidth()-half,Math.max(half,x));
            float cy=y+a+dp(28)>getHeight()?y-a-dp(14):y+a+dp(14);
            paint.setColor(0xc0111115);canvas.drawRoundRect(cx-half,cy-dp(10),cx+half,cy+dp(10),dp(5),dp(5),paint);
            paint.setColor(shade);canvas.drawText(label,cx,cy-(paint.ascent()+paint.descent())*.5f,paint);
        }
    }
    private void report(){
        String line=lens.name+"  ·  "+(video?movie.label():photo.label());
        if(preview!=null)line+="\n预览 "+preview;
        if(state==ERROR)line+="\n"+status;
        if(camera!=null&&!camera.diagnostic().isEmpty())line+="\n上次回退 · "+camera.diagnostic();
        line+="\nLUT · "+(lutReady?lookName(look)+(rawMonitor?" · RAW":" · SDR"):"不可用");
        if(!monitorNote.isEmpty())line+="\n"+monitorNote;
        DeviceCatalog.show(this,line);
    }
    private void about(){
        if(!idle())return;
        String[] help={"设备检测","超分拍摄","录像与 LUT","点按对焦","X200s 专用"};
        tray.choices("通用相机 · 拍摄帮助",catalog.pro?help:Arrays.copyOf(help,4),-1,i->{
            if(i==0){report();return;}
            if(i==4){DeviceCatalog.switchTo(this,false);return;}
            String[] notes={"选择 HDR 或超分，持稳到原片保存。融合在后台进行，可继续拍摄。点「历史」查看进度、重试或开启通知。",
                "SDR、8 位 RAW 转 Log 或 HLG10。录像无声，LUT 仅用于监看，待机时使用 SDR 模拟。",
                "点画面对焦，绿色框表示已合焦。进入设备检测可查看镜头限制。"};
            toast(notes[i-1]);
        });
    }
    private void lenses(){
        String[] names=new String[catalog.lenses.size()];
        for(int i=0;i<names.length;i++){
            Lens l=catalog.lenses.get(i);
            names[i]=l.name+"\n"+(l.hasRaw()?l.outputs.get(0).label():"无可读 RAW")+
                (l.video.isEmpty()?"":"  ·  视频");
        }
        tray.choices("镜头 · Camera2 ID 与焦距",names,catalog.lenses.indexOf(lens),i->{
            if(!idle())return;
            lens=catalog.lenses.get(i);
            chooseDefaults();
            reopen();
        });
    }
    private Output presetRaw(int frames) {
        if (frames == 1) return lens.fastRaw();
        if (lens.canShift(photo, frames)) return photo;
        for (Output option : lens.outputs) if (lens.canShift(option, frames)) return option;
        return null;
    }

    private void scenes() {
        if (!idle()) return;
        Output detail = presetRaw(16);
        Output hdr = presetRaw(48);
        Output quick = presetRaw(1);
        Output log = lens.logSources.isEmpty() ? null : lens.logSources.get(0);
        String rawHint = lens.hasRaw() ? "无合适尺寸" : "无 RAW";
        String logHint = lens.hasRaw() ? "无匹配编码" : "无 RAW";
        String[] titles = {
            "手持细节\n" + (detail == null ? rawHint : "16 张超分"),
            "大光比静物\n" + (hdr != null ? "HDR 48 张" : !lens.manual ? "需手动曝光" : rawHint),
            "快速单拍\n" + (quick == null ? rawHint : "RAW"),
            "电影灰片\n" + (log == null ? logHint : "RF-Log")
        };
        Output[] choices = {detail, hdr, quick, log};
        tray.scenes(titles, i -> choices[i] != null, i -> {
            if (!idle()) return;
            status = "";
            if (i == 3) {
                video = true;
                setLog(LogProfile.RFLOG, log);
                return;
            }
            boolean changeStream = video || photo != choices[i] || state == ERROR;
            video = false;
            photo = choices[i];
            count = i == 0 ? -16 : i == 1 ? -48 : 1;
            if (count == -48) bracketStops = 1;
            if (changeStream) reopen();
            else drawControls();
        });
    }
    private String profileName(){
        return curve!=null?curve.name():movie!=null&&movie.hlg?"HLG10":"SDR";
    }
    private List<PortableVideo.Option> options(boolean hlg){
        return curve!=null?lens.logOptions(logSource):hlg?lens.hlg:lens.video;
    }
    private void selectMovie(boolean hlg){
        List<PortableVideo.Option> choices=options(hlg);
        movie=choices.isEmpty()?null:choices.get(0);
        String name=prefs.getString("movie:"+lens.key+":"+profileName(),"");
        for(PortableVideo.Option o:choices)if(o.label().equals(name))movie=o;
    }
    private void profiles(){
        String[] names={"SDR  ·  相机原生处理","RAW → Log  ·  8 位输入\n"+
            (logSource==null?lens.logReason():"选择曲线和 RAW 尺寸，编码按本机能力匹配"),
            "HDR  ·  HLG10\n"+(lens.hlg.isEmpty()?"需 Android 13、HLG10 与 SDR 同开及 HEVC Main10":"BT.2020 · 10 位 HEVC")};
        tray.choices("录像模式 · LUT 只影响监看",names,curve!=null?1:movie.hlg?2:0,
            i->i==0||(i==1?logSource!=null:!lens.hlg.isEmpty()),i->{
                if(!idle()||!video)return;
                if(i==1){logProfiles();return;}
                curve=null;
                selectMovie(i==2);
                reopen();
            });
    }
    private void logProfiles(){
        LogProfile[] curves={LogProfile.RFLOG,LogProfile.SLOG3,LogProfile.SLOG2,LogProfile.VLOG,LogProfile.LOGC3};
        String[] names=new String[curves.length];
        for(int i=0;i<names.length;i++)names[i]=curves[i].description();
        tray.choices("RAW 转 Log · 保留灰片",names,Arrays.asList(curves).indexOf(curve),i->{
            LogProfile selected=curves[i];
            if(lens.logSources.size()==1){setLog(selected,lens.logSources.get(0));return;}
            String[] sources=new String[lens.logSources.size()];
            for(int j=0;j<sources.length;j++){
                Output o=lens.logSources.get(j);
                int hz=lens.rawRate(o);
                sources[j]=o.label()+(hz>0?"\n传感器声明上限约 "+hz+" fps":"");
            }
            tray.choices("输入 RAW · 帧率以实录为准",sources,lens.logSources.indexOf(logSource),
                    j->setLog(selected,lens.logSources.get(j)));
        });
    }
    private void setLog(LogProfile selected,Output raw){
        curve=selected;logSource=raw;selectMovie(false);reopen();
    }
    private int slots(int mode){
        return RawWindow.depth(mode,DeviceCatalog.pixels(photo.size),Runtime.getRuntime().maxMemory(),lowRam);
    }
    private void speedOptions(){
        if(!idle()||video||photo==null||!photo.raw())return;
        String[] options={"自动 · "+slots(RawWindow.AUTO)+" 帧\n按内存调节",
            "高速 · "+slots(RawWindow.FAST)+" 帧\n较高内存占用","兼容 · 单发\n存完再拍"};
        tray.choices("RAW 连拍速度 · 保持当前尺寸",options,speedMode,i->{
            speedMode=i;
            prefs.edit().putInt("burstSpeed:"+lens.key,i).apply();
            reopen();
        });
    }
    private void selectOutput(Output o){
        photo=o;
        if(!o.raw()||count==HDR3&&!lens.canHdr(o)||count<HDR3&&!lens.canShift(o,-count)){
            if(count!=1)toast("该格式与当前拍摄模式不兼容，已切换为单张");
            count=1;
        }
        reopen();
    }
    private void formats(){
        String[] labels;
        int selected;
        List<PortableVideo.Option> choices=video?options(movie.hlg):Collections.emptyList();
        if(video){
            labels=new String[choices.size()];selected=choices.indexOf(movie);
            for(int i=0;i<labels.length;i++)labels[i]=choices.get(i).label();
        }else{
            labels=new String[lens.outputs.size()];selected=lens.outputs.indexOf(photo);
            for(int i=0;i<labels.length;i++){
                Output o=lens.outputs.get(i);
                String timing=lens.rateLabel(o);
                labels[i]=o.label()+(timing.isEmpty()?"":"\n"+timing);
            }
        }
        boolean fast=!video&&lens.fastRaw()!=null;
        if(fast){
            labels=Arrays.copyOf(labels,labels.length+1);
            labels[labels.length-1]="连拍优先\n"+lens.fastRaw().label();
        }
        String title=video?(curve!=null?curve.label:profileName())+" · 无声 MP4":"照片格式与尺寸 · 声明值供参考";
        tray.choices(title,labels,selected,i->{
            if(!idle())return;
            if(video){movie=choices.get(i);reopen();return;}
            if(i<lens.outputs.size()){selectOutput(lens.outputs.get(i));return;}
            Output o=lens.fastRaw();
            if((count==HDR3&&!lens.canHdr(o))||(count<HDR3&&!lens.canShift(o,-count))){
                toast("最快档不支持当前合成模式，请手动选择其他 RAW");return;
            }
            selectOutput(o);
        });
    }
    private void switchMode(boolean movieMode){
        if(video==movieMode||!idle())return;
        if(movieMode&&movie==null){toast("该镜头没有匹配的视频编码组合");return;}
        if(!movieMode&&photo==null){toast("该镜头没有可用的照片输出");return;}
        video=movieMode;reopen();
    }
    private String countName(){
        if(count==HDR3)return "HDR ±1 EV";
        if(count<0)return count==-48?"HDR 48 ±"+bracketStops:"超分 "+(-count);
        return count==0?"持续连拍":count==1?"单张":count+" 张";
    }
    private String shiftLabel(int n){
        String title=(n==48?"HDR 超分":"超分")+" "+n+" 张";
        if(!lens.canShift(photo,n))return title+"\n"+(n==48&&!lens.manual?"镜头未开放手动曝光":"请选择兼容的 RAW 尺寸");
        int w=photo.size.getWidth(),h=photo.size.getHeight();
        title+=PortableNativeShift.supports(w,h,n)?" · C++":" · Java";
        long bytes=PortableShift.bytes(w,h,n)+CaptureBudget.RESERVE;
        return String.format(Locale.CHINA,"%s\n预留 %.1f GiB",title,
            Math.ceil(bytes*10.0/(1L<<30))/10);
    }
    private boolean modeAvailable(int value){
        if(value==1)return true;
        if(photo==null||!photo.raw())return false;
        if(value==HDR3)return lens.canHdr(photo);
        return value>=0||lens.canShift(photo,-value);
    }
    private int modeIndex(){
        for(int i=0;i<PHOTO_MODES.length;i++)if(PHOTO_MODES[i]==count)return i;
        return 0;
    }
    private void sequence(){
        String hdr=lens.canHdr(photo)?"3 张 ±1 EV":
            !photo.raw()&&lens.hasRaw()?"请先切换照片格式为 RAW":lens.hdrReason();
        String[] items={"单张","HDR\n"+hdr,shiftLabel(16),shiftLabel(32),shiftLabel(48),shiftLabel(64),
            "连拍 8 张 · 仅原片","连拍 16 张 · 仅原片","持续连拍  ·  再按停止"};
        tray.choices("照片拍摄模式",photo.raw()?items:Arrays.copyOf(items,2),modeIndex(),
            i->modeAvailable(PHOTO_MODES[i]),i->{
                if(!idle()||video)return;
                if(PHOTO_MODES[i]==-48){
                    String[] stops={"±1 EV · ½× / 1× / 2×","±2 EV · ¼× / 1× / 4×","±3 EV · ⅛× / 1× / 8×"};
                    tray.choices("48 张 HDR 超分 · 每档 16 张",stops,bracketStops-1,j->{
                        if(!idle()||video||!lens.canShift(photo,48))return;
                        count=-48;bracketStops=j+1;
                        status="";
                        BracketDialog.save(this,bracketStops);
                        drawControls();
                    });
                }else{count=PHOTO_MODES[i];status="";drawControls();}
            });
    }
    private String evTitle(int steps){
        Rational step=lens.info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        return String.format(Locale.US,"EV %+.1f",step==null?0f:steps*step.floatValue());
    }
    private void exposure(){
        Range<Integer> range=lens.info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if(range==null||range.getLower().equals(range.getUpper())){toast("该镜头没有曝光补偿档位");return;}
        tray.exposure(range.getLower(),range.getUpper(),ev,this::evTitle,this::applyEv);
    }
    private void applyEv(int steps){
        if(camera==null||state!=READY||ev==steps)return;
        ev=steps;
        camera.ev(ev);
        showEv();
    }
    private void showEv(){
        String label=evTitle(ev);
        evKey.setText(label);
        evKey.setContentDescription(label+" · 横滑调节或点按打开滑杆");
    }
    /** Tap for the full strip, or drag in one gesture without changing the visible controls. */
    private final class QuickAdjust implements View.OnTouchListener {
        private int initial;
        private float start, startY;
        private boolean dragging;
        private int lastStep;

        @Override public boolean onTouch(View view,MotionEvent event){
            if(!view.isEnabled()||view==extra&&(video||photo==null||!photo.raw()))return false;
            switch(event.getActionMasked()){
                case MotionEvent.ACTION_DOWN:
                    start=event.getRawX();
                    startY=event.getRawY();
                    dragging=false;
                    lastStep=0;
                    initial=ev;
                    if(view==lutKey)for(int i=0;i<LookCatalog.ORDER.length;i++)if(LookCatalog.ORDER[i]==look)initial=i;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float delta=event.getRawX()-start;
                    if(!dragging&&Math.abs(delta)<dp(8))return true;
                    dragging=true;
                    view.getParent().requestDisallowInterceptTouchEvent(true);
                    if(view==extra){
                        int step=Math.round(-delta/dp(36));
                        if(step!=lastStep){
                            moveMode(step-lastStep);
                            lastStep=step;
                        }
                    }else if(view==lutKey){
                        int index=Math.floorMod(initial+Math.round(delta/dp(28)),LookCatalog.ORDER.length);
                        if(look!=LookCatalog.ORDER[index])applyLook(LookCatalog.ORDER[index]);
                    }else{
                        Range<Integer> range=lens.info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                        if(range!=null)applyEv(range.clamp(initial+Math.round(delta/dp(14))));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if(!dragging&&Math.abs(event.getRawY()-startY)<dp(12))view.performClick();
                    return true;
                default:return true;
            }
        }
        private void moveMode(int steps){
            if(!idle())return;
            int index=modeIndex();
            int direction=Integer.signum(steps);
            for(int n=0;n<Math.abs(steps);n++){
                do{
                    index=Math.floorMod(index+direction,PHOTO_MODES.length);
                }while(!modeAvailable(PHOTO_MODES[index]));
            }
            count=PHOTO_MODES[index];
            status="";
            drawControls();
        }
    }
    private void transform(){
        if(preview==null||texture.getWidth()==0||texture.getHeight()==0)return;
        // The producer already applied lens orientation and front mirroring.
        // Undo TextureView's non-uniform stretch before rotating into the current display.
        int rotation=FinderRotation.degrees(texture);
        int sourceWidth=lens.angle%180==0?preview.getWidth():preview.getHeight();
        int sourceHeight=lens.angle%180==0?preview.getHeight():preview.getWidth();
        int w=texture.getWidth(),h=texture.getHeight();
        boolean swap=rotation%180!=0;
        float scale=Math.min(w/(float)(swap?sourceHeight:sourceWidth),h/(float)(swap?sourceWidth:sourceHeight));
        Matrix m=new Matrix();
        m.setScale(scale*sourceWidth/w,scale*sourceHeight/h,w*.5f,h*.5f);
        m.postRotate(-rotation,w*.5f,h*.5f);
        m.invert(inverse);
        texture.setTransform(m);
        guides.geometry(m,w,h);
        marker.hide();
    }
    private void updateBack(){
        interceptBack(tray.open()||state==SAVING||state==RECORDING||state==CAPTURING);
    }
    private void drawControls(){
        updateBack();
        for(View v:new View[]{history,probe,lensKey,evKey,speedKey,format,budget,sceneKey,extra,stillKey,videoKey})v.setEnabled(idle());
        mode.setEnabled(idle()||state==RECORDING);
        stillKey.setTextColor(video?SOFT:AMBER);videoKey.setTextColor(video?AMBER:SOFT);
        stillKey.setAlpha(photo==null?.35f:1f);videoKey.setAlpha(movie==null?.35f:1f);
        showEv();lensKey.setText(lens.name+" ﹀");
        speedKey.setVisibility(!video&&photo!=null&&photo.raw()?View.VISIBLE:View.GONE);
        speedKey.setText((speedMode==RawWindow.FAST?"高速":speedMode==RawWindow.SERIAL?"兼容":"自动")+" ﹀");
        speedKey.setTextColor(speedMode==RawWindow.FAST?AMBER:WHITE);
        speedKey.setContentDescription("RAW 连拍速度 "+speedKey.getText());
        extra.setText((video?(curve!=null?curve.label:movie.hlg?"HDR HLG":"SDR"):countName())+" ﹀");
        extra.setContentDescription(!video&&photo.raw()?countName()+" · 横滑切换拍摄模式":extra.getText());
        extra.setTextColor((video?curve!=null||movie.hlg:count<0)?AMBER:WHITE);
        format.setText((video?movie.label():photo.label())+"  ﹀");
        showBudget();
        ui.removeCallbacks(motionTick);
        motionTick.run();
        help.setText(video?(curve!=null?logSource.label()+" → Log 8 位 · SDR 取景":
            movie.hlg?"HDR HLG10 · BT.2020 · SDR 取景 · 无声 MP4":"点 SDR 选 Log 或 HDR  ·  无声 MP4"):
            count==HDR3?"请持稳 · 0 / −1 / +1 EV · 保留原片与合成 DNG":
            count==-48?"0 / −"+bracketStops+" / +"+bracketStops+" EV · 各 16 张 · 机内超分":
            count<0?"手持稳拍静物 · 保留原片 · 轻微位移用于超分":
            photo.raw()?"横滑调节 EV、LUT 或拍摄模式 · 点按展开":"JPEG 保存至相册  ·  原始格式由镜头决定");
        showStatus();
        showLook();
        timer.setVisibility(state==RECORDING?View.VISIBLE:View.GONE);
        shutter.setContentDescription(state==RECORDING||state==CAPTURING?"停止":video?"开始录像":"拍照");
        shutter.setEnabled(state==READY||state==RECORDING||state==CAPTURING||state==ERROR);
        shutter.invalidate();
    }
    private final Runnable motionTick = new Runnable() {
        @Override public void run() {
            if (!active || state != CAPTURING || camera == null || video || count >= HDR3) {
                ring.update(null, 0, 0);
                return;
            }
            PortableShot shot = camera.activeShot();
            if (shot != null) ring.update(shot.motion, shot.saved, -count);
            ui.postDelayed(this, 125);
        }
    };

    private final Runnable checkSpace = new Runnable() {
        @Override public void run() {
            if (!active) return;
            if (state == CAPTURING || state == RECORDING || state == SAVING) {
                ui.postDelayed(this, 2000);
                return;
            }
            storage.execute(() -> {
                long available;
                try { available = Take.root(getApplicationContext()).getUsableSpace(); }
                catch (java.io.IOException | RuntimeException e) { available = -1; }
                long value = available;
                ui.post(() -> {
                    if (!active) return;
                    freeBytes = value;
                    showBudget();
                    ui.removeCallbacks(this);
                    ui.postDelayed(this, 4000);
                });
            });
        }
    };

    private void showBudget() {
        if (!video && (photo == null || !photo.raw())) {
            budget.setVisibility(View.GONE);
            return;
        }
        budget.setVisibility(View.VISIBLE);
        long required;
        String estimate;
        if (video) {
            long perMinute = (long)movie.bitrate * 60 / 8;
            required = CaptureBudget.RESERVE + perMinute;
            estimate = "目标 " + CaptureBudget.bytes(perMinute) + "/分 · 无声";
        } else {
            long pixels = DeviceCatalog.pixels(photo.size);
            int frames = Math.abs(count);
            long bytes = CaptureBudget.rawFrame(pixels) * Math.max(1, frames);
            String engine = "";
            if (count < HDR3) {
                int w = photo.size.getWidth(), h = photo.size.getHeight();
                bytes = PortableShift.bytes(w, h, frames);
                engine = PortableNativeShift.supports(w, h, frames) ? "C++ · " : "Java · ";
            } else if (count == HDR3) {
                bytes = CaptureBudget.hdr(pixels);
            }
            required = CaptureBudget.RESERVE + bytes;
            int stops = count == -48 ? bracketStops : count == HDR3 ? 1 : 0;
            String key = CaptureBudget.timingKey(lens.key, photo.key(), count, stops, speedMode);
            long previous = prefs.getLong(key, 0);
            long exposure = camera == null ? 0 : camera.meteredNs();
            long interval = photo.rate.stallNs < 0 ? 0 : photo.rate.interval();
            String time = CaptureBudget.duration(frames, previous, interval, exposure, stops);
            estimate = engine + time + " · " + (count == 0 ? "每张约 " + CaptureBudget.bytes(bytes)
                    : "预留 " + CaptureBudget.bytes(required));
        }
        boolean shortfall = freeBytes >= 0 && freeBytes < required;
        budget.setTextColor(shortfall ? 0xffff9987 : SOFT);
        String line = estimate + " · " + CaptureBudget.space(required, freeBytes);
        budget.setText(line);
    }
    private final FusionService.Listener fusionListener = (id, result) -> {
        if (!active || state != READY) return;
        if (!result.isEmpty()) status = result;
        showStatus();
    };
    private void showStatus() {
        String queue = state == READY ? FusionService.summary() : "";
        String text = queue.isEmpty() ? status : "后台 · " + queue + "\n可继续拍摄 · 点此查看历史";
        if (state == ERROR) text += "\n点此重试，或切换镜头";
        notice.setText(text);
        notice.setClickable(state == ERROR || !queue.isEmpty());
        notice.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }
    private final Runnable tick=new Runnable(){
        public void run(){
            if(!active||state!=RECORDING)return;
            long t=(SystemClock.elapsedRealtime()-started)/1000;
            timer.setText(String.format(Locale.US,"%02d:%02d:%02d",t/3600,t/60%60,t%60));
            ui.postDelayed(this,300);
        }
    };
    private void shoot(){
        tray.close();
        if(state==ERROR){reopen();return;}
        if(camera==null)return;
        if(state==CAPTURING||state==RECORDING){camera.stop();state=SAVING;status="正在保存…";}
        else if(state==READY){
            int r=(lens.angle+(lens.front?-degrees:degrees)+360)%360;
            camera.shoot(r,count,bracketStops);state=SAVING;status="正在准备…";
        }
        drawControls();
    }
    private void changed(PortableCamera sender,int next,String msg,Output raw,PortableVideo.Option clip,Size size){
        ui.post(()->{
            if(!active||sender!=camera)return;
            // A committed frame changes the counter, not the controls, budget or preview transform.
            if(state==CAPTURING&&next==CAPTURING&&raw==photo&&Objects.equals(size,preview)){
                status=msg;
                showStatus();
                return;
            }
            if(video)movie=clip;else{
                photo=raw;
                if(!photo.raw()||count==HDR3&&!lens.canHdr(photo)
                        ||count<HDR3&&!lens.canShift(photo,-count))count=1;
            }
            if(size!=null){preview=size;transform();}
            state=next;status=msg;
            if(next==ERROR||next==SAVING||next==CAPTURING)tray.close();
            if(state==READY&&!prefs.getBoolean("matched",false)){
                if(status.isEmpty())status="已匹配 "+(video?movie.label():photo.label())+
                    (lens.hasRaw()?"":"\n该镜头没有公开可读的 RAW");
                prefs.edit().putBoolean("matched",true).apply();
            }
            if(state==READY||state==RECORDING){
                SharedPreferences.Editor edit=prefs.edit().putString("lens",lens.key).putBoolean("video",video);
                if(!video)edit.putString("photo:"+lens.key,photo.key());
                else if(state==RECORDING){
                    edit.putString("mode:"+lens.key,profileName()).putString("movie:"+lens.key+":"+profileName(),movie.label());
                    if(curve!=null)edit.putString("source:"+lens.key,logSource.key());
                }
                edit.apply();
            }
            if(state==RECORDING){started=SystemClock.elapsedRealtime();ui.removeCallbacks(tick);tick.run();}
            drawControls();
        });
    }
    private void reopen(){
        if(!active||switching)return;
        tray.close();guides.setDisplay(null);
        state=OPENING;marker.hide();lutReady=rawMonitor=false;status="正在切换…";drawControls();
        PortableCamera old=camera;camera=null;
        if(old==null){open();return;}
        switching=true;
        old.replace(()->ui.post(()->{switching=false;open();}));
    }
    private void open(){
        if(!active||camera!=null||switching||!texture.isAvailable())return;
        SurfaceTexture s=texture.getSurfaceTexture();if(s==null)return;
        camera=new PortableCamera(this,s,lens,video&&curve!=null?logSource:photo,video?movie:null,ev,curve,this::changed);
        guides.setDisplay(camera.previewDisplay());
        monitorNote="";lutReady=rawMonitor=false;
        look=prefs.getInt(lookPref(),logMonitor()?1:0);
        if(look<0||look>=LookCatalog.NAMES.length)look=0;
        camera.hud(this,look);camera.speed(speedMode,lowRam);camera.open();
    }
    private void close(){
        if(guides!=null)guides.setDisplay(null);
        if(tray!=null)tray.close();
        if(camera!=null){camera.close();camera=null;}
        ui.removeCallbacks(tick);
        ui.removeCallbacks(motionTick);
        if(ring!=null)ring.update(null,0,0);
        if(marker!=null)marker.hide();
    }
    @Override protected void onResume(){
        super.onResume();if(catalog==null||isFinishing())return;
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){restart();return;}
        active=true;orientation.enable();guides.setRunning(true);
        checkSpace.run();
        FusionService.listen(fusionListener);
        state=OPENING;status="正在打开镜头…";drawControls();open();
    }
    @Override protected void onPause(){
        ui.removeCallbacks(checkSpace);
        FusionService.detach(fusionListener);
        active=false;if(orientation!=null)orientation.disable();
        if(guides!=null)guides.setRunning(false);
        close();super.onPause();
    }
    @Override protected void onDestroy(){
        storage.shutdown();
        super.onDestroy();
    }
    @Override boolean consumeBack(){
        if(tray!=null&&tray.open()){tray.close();return true;}
        if(state==CAPTURING||state==RECORDING){shoot();return true;}
        return state==SAVING;
    }
    public void onSurfaceTextureAvailable(SurfaceTexture s,int w,int h){open();}
    public void onSurfaceTextureSizeChanged(SurfaceTexture s,int w,int h){transform();}
    public void onSurfaceTextureUpdated(SurfaceTexture s){}
    public boolean onSurfaceTextureDestroyed(SurfaceTexture s){close();return true;}
    private final class ButtonFace extends View{
        final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        ButtonFace(){super(PortableActivity.this);}
        @Override protected void onDraw(Canvas c){
            c.translate(getWidth()*.5f,getHeight()*.5f);
            p.setStyle(Paint.Style.STROKE);p.setStrokeWidth(dp(3));p.setColor(isEnabled()?WHITE:SOFT);
            c.drawCircle(0,0,dp(36),p);p.setStyle(Paint.Style.FILL);
            p.setColor(!isEnabled()?0xff45454a:video?RED:WHITE);
            if(state==RECORDING||state==CAPTURING)c.drawRoundRect(-dp(15),-dp(15),dp(15),dp(15),dp(5),dp(5),p);
            else c.drawCircle(0,0,dp(30),p);
        }
    }
}
