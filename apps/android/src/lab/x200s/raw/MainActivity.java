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

public final class MainActivity extends BackActivity {
    static final int BG=0xff090a0c,WHITE=0xfff8f8f6,SOFT=0xffb3b6be,AMBER=0xffffce69,RED=0xffff444b;
    static final int M=ViewGroup.LayoutParams.MATCH_PARENT,W=ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private LiveView view;
    private FrameLayout monitor;
    private StabilityRing ring;
    private LogMonitor logView;
    private TextView wbKey;
    private View cardBox;
    private boolean sampling,cardExposure,cardSent;
    private int oldCardIso,oldCardDen,oldCardEv;
    private LinearLayout evPanel;
    private SeekBar evBar;
    private TextView evReset,evSpeed;
    private int captureEv,transition;
    private long sampleAt;
    private TextView chip,lutBtn,waveBtn,zebraBtn,autoBtn,isoBtn,shutterBtn;
    private boolean wave,benchMode,tele,switching;
    private TextView wideKey,teleKey;
    private int look,lastLook=LookCatalog.STANDARD_709;
    static final String[] NAMES=LookCatalog.NAMES;
    private static final String[] NOTES={"原始 Log 亮度","自然还原 · 柔和高光","冷影暖光 · 柔黑","明暗分明 · 银灰","通透日光 · 浅青","冷影暖肤 · 立体","蓝紫灯光 · 深黑","低饱和 · 冷钢色","柔粉肤色 · 奶油白","浓郁红绿 · 深黑","日光柔肤 · 青绿阴影","夜色蓝影 · 暖灯","深黑 · 冷暖分离","5203 日光负片模拟","5219 钨光负片模拟","64 日光反转片模拟","明亮中灰 · 自然白"};
    static final int[][] PALETTES={
        {0xff5d6065,0xff8a8d90,0xffb9bcc0},{0xff273642,0xff7c957b,0xfff2d397},
        {0xff284854,0xffbf8253,0xffffe6ba},{0xff16171b,0xff8c8d8f,0xfffafafa},
        {0xff5bb8c3,0xffccecd9,0xffffefd4},{0xff005b6d,0xffbd784c,0xffffc276},
        {0xff08cedc,0xff4422bc,0xffff419c},{0xff324354,0xff8c9eac,0xffe0e7ec},
        {0xffbb6963,0xfff6b292,0xffffeddd},{0xff075346,0xffaea047,0xffde4032},
        {0xff53776c,0xffd59e72,0xffffecd7},{0xff1e345c,0xff789599,0xfff4bb7b},
        {0xff11202a,0xffb65c46,0xffffe5bb},{0xff295c68,0xffbea078,0xfff9edd6},
        {0xff102142,0xff738685,0xffffb87b},{0xff182b51,0xffba392a,0xffedc55f},
        {0xff435a69,0xffabc4b6,0xfffff2ca}};
    private LinearLayout adjust,lookPanel;
    private HorizontalScrollView lookStrip;
    private final TextView[] lookKeys=new TextView[NAMES.length];
    private static final LogProfile[] PROFILES=LogProfile.values();
    private static final int SHIFT=3+PROFILES.length;
    private int shiftCount=16,bracketStops=1;
    private boolean hdrPhoto(){return photo()&&shiftCount==ShiftBracket.HDR;}
    private String photoName(){return hdrPhoto()?"HDR 超分":"摇摇乐";}
    private TextView libraryLabel,speedLabel;
    private boolean photo(){return format==SHIFT;}
    private LogProfile profile(){return cine()?PROFILES[format-3]:LogProfile.SLOG3;}
    private void readLook(){
        look=Math.max(0,Math.min(NAMES.length-1,prefs.getInt("look13",prefs.getBoolean("lut",false)?1:0)));
        lastLook=look==0?Math.max(1,Math.min(NAMES.length-1,prefs.getInt("lastLook",LookCatalog.STANDARD_709))):look;
    }
    private int storedRate(){
        if(photo())return 30;
        int n=prefs.getInt(cine()?"logFps":"dngFps",prefs.getInt("fps",30));
        return n==24||(n==18&&cine())?n:30;
    }
    private int zeb,isoSet,den;
    private boolean cine(){return format>=3&&format<SHIFT;}
    private boolean inUse(){return sampling||(engine!=null&&engine.busy());}
    private static boolean cleaned;
    
    private TextView space,timer,guide,ev,info,status,access,speed,mode;
    private HistoryDialog history;
    private View library,grid;
    private ButtonFace shutter;
    private Engine engine;
    private SharedPreferences prefs;
    private OrientationEventListener position;
    private int rate=24,orientation,format;
    private LogBitrate bitrate=LogBitrate.AUTO;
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs=getSharedPreferences("raw",MODE_PRIVATE);
        format=prefs.getInt("format13",prefs.getInt("format12",3));
        if(format<0||format>=3+PROFILES.length)format=3;
        if(prefs.getBoolean("shiftMode19",false))format=SHIFT;
        shiftCount=prefs.getInt("shiftCount",16);
        bracketStops=BracketDialog.read(this);
        if(!ShiftBracket.valid(shiftCount))shiftCount=16;
        tele=prefs.getBoolean("tele13",false);rate=storedRate();
        transition=ExposureControl.speed(prefs.getInt("exposureRate18",0));
        bitrate=LogBitrate.stored(prefs.getInt("logBitrateMbps",0));
        readLook();wave=prefs.getBoolean("wave",false);zeb=prefs.getInt("zebra",0);
        if(!cleaned){cleaned=true;MovieTake.recoverTest(getApplicationContext());new Thread(()->ExportJob.recover(getApplicationContext()),"Pending export cleanup").start();}
        showGrid=prefs.getBoolean("grid",false);
        LinearLayout root=row(true);root.setBackgroundColor(BG);
        SafeArea.bind(this,root);
        LinearLayout header=row(false);header.setPadding(dp(17),0,dp(6),0);
        add(root,header,M,dp(48),0);
        View mark=new Glyph(0);add(header,mark,dp(25),dp(28),0);
        TextView logo=text("原帧",17,WHITE,true);logo.setLetterSpacing(.06f);logo.setPadding(dp(7),0,dp(8),0);
        add(header,logo,W,M,0);
        TextView tag=chip=text("LOG",10,BG,true);tag.setLetterSpacing(.05f);tag.setBackground(fill(AMBER,4));
        logo.setOnClickListener(v->{if(!inUse())DeviceCatalog.show(this,"X200s · 专用模式");});
        add(header,tag,dp(35),dp(18),0);
        history=new HistoryDialog(this);
        space=text("可录 --:--  ·  历史",12,SOFT,true);space.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        space.setOnClickListener(v->openHistory(0));
        space.setPadding(0,0,dp(7),0);add(header,space,0,M,1);
        space.setAutoSizeTextTypeUniformWithConfiguration(8,12,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        wbKey=text("AWB",12,WHITE,true);
        wbKey.setAutoSizeTextTypeUniformWithConfiguration(9,12,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        wbKey.setOnClickListener(v->balanceMenu());add(header,wbKey,dp(55),dp(48),0);
        grid=new Glyph(1);grid.setContentDescription("切换九宫格");add(header,grid,dp(48),dp(48),0);
        grid.setOnClickListener(v->{showGrid=!showGrid;view.setGrid(showGrid);logView.setGrid(showGrid);grid.invalidate();
            prefs.edit().putBoolean("grid",showGrid).apply();});
        FrameLayout stage=new FrameLayout(this){
            @Override protected void onMeasure(int ws,int hs){
                int width=MeasureSpec.getSize(ws),height=MeasureSpec.getSize(hs);
                if(monitor!=null){
                    float aspect=cine()?16f/9:4f/3;
                    if(view.relativeRotation()%180!=0)aspect=1/aspect;
                    int w=Math.min(width,Math.round(height*aspect));
                    monitor.getLayoutParams().width=w;
                    monitor.getLayoutParams().height=Math.round(w/aspect);
                }
                super.onMeasure(ws,hs);
            }
        };
        LinearLayout deck=row(true);
        add(root,new AdaptivePane(stage,deck,false),M,0,1);
        monitor=new FrameLayout(this);stage.addView(monitor,place(M,M,Gravity.CENTER,0));
        view=new LiveView(this);view.setGrid(showGrid);
        view.setFocusListener((x,y)->{if(engine!=null)engine.focus(x,y);});
        monitor.addView(view,place(M,M,Gravity.CENTER,0));
        logView=new LogMonitor(this);
        new FinderRotation(stage,()->{
            stage.requestLayout();
            view.invalidate();
            logView.invalidate();
        });
        logView.setGrid(showGrid);
        logView.setFocusListener((x,y)->{if(engine!=null)engine.focus(x,y);});
        monitor.addView(logView,place(M,M,Gravity.CENTER,0));
        cardBox=new View(this){
            final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
            @Override protected void onDraw(Canvas c){
                float w=getWidth(),h=getHeight();
                p.setStyle(Paint.Style.STROKE);
                p.setColor(Color.BLACK);p.setStrokeWidth(dp(3));
                c.drawRect(.475f*w,.475f*h,.525f*w,.525f*h,p);
                p.setColor(AMBER);p.setStrokeWidth(dp(1));
                c.drawRect(.475f*w,.475f*h,.525f*w,.525f*h,p);
            }
        };
        cardBox.setVisibility(View.GONE);
        monitor.addView(cardBox,place(M,M,Gravity.CENTER,0));
        ring=new StabilityRing(this);
        monitor.addView(ring,place(M,M,Gravity.CENTER,0));
        loadMatrix();
        for(int i=0;i<2;i++){
            View fade=new View(this);
            fade.setBackground(new GradientDrawable(i==0?GradientDrawable.Orientation.TOP_BOTTOM:
                GradientDrawable.Orientation.BOTTOM_TOP,new int[]{0x85000000,0x00000000}));
            monitor.addView(fade,place(M,dp(76),i==0?Gravity.TOP:Gravity.BOTTOM,0));
        }
        timer=text("00:00:00",14,WHITE,true);timer.setLetterSpacing(.05f);timer.setBackground(fill(0xb6111115,14));
        timer.setPadding(dp(10),0,dp(10),0);
        timer.setAutoSizeTextTypeUniformWithConfiguration(9,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        monitor.addView(timer,place(W,dp(29),Gravity.TOP|Gravity.CENTER_HORIZONTAL,13));
        LinearLayout metrics=row(false);metrics.setPadding(dp(8),0,dp(8),0);
        monitor.addView(metrics,place(M,dp(47),Gravity.BOTTOM,0));
        ev=text("ISO —    1/—",10,WHITE,true);ev.setGravity(Gravity.CENTER_VERTICAL|Gravity.START);
        ev.setShadowLayer(5,0,1,Color.BLACK);add(metrics,ev,0,M,1);
        LinearLayout lenses=row(false);lenses.setBackground(fill(0xaf101114,24));
        add(metrics,lenses,dp(90),dp(44),0);
        wideKey=lensKey(lenses,"1×",false);
        teleKey=lensKey(lenses,"3×",true);
        styleLenses();
        info=text("4 : 3",12,WHITE,true);info.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        info.setShadowLayer(5,0,1,Color.BLACK);add(metrics,info,0,M,1);
        info.setOnClickListener(v->toggleExposure());
        for(TextView t:new TextView[]{ev,info})
            t.setAutoSizeTextTypeUniformWithConfiguration(8,11,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        LinearLayout prompt=row(true);monitor.addView(prompt,place(M,W,Gravity.CENTER,12));
        status=text("",14,SOFT,false);status.setSingleLine(false);status.setMaxLines(4);
        add(prompt,status,M,W,0);access=text("允许使用相机",14,BG,true);access.setBackground(fill(AMBER,25));
        access.setOnClickListener(v->retry());access.setVisibility(View.GONE);
        LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(dp(160),dp(46));ap.topMargin=dp(18);
        prompt.addView(access,ap);
        adjust=row(false);adjust.setPadding(dp(8),0,dp(8),0);
        add(deck,adjust,M,dp(49),0);
        autoBtn=control(adjust,"自动",.78f,v->toggleAE());
        shutterBtn=control(adjust,"1/60",1.03f,v->chooseShutter());
        isoBtn=control(adjust,"ISO 400",1.25f,v->chooseIso());
        lutBtn=control(adjust,"灰片",1.02f,v->chooseLook());
        lutBtn.setOnLongClickListener(v->{look=look==0?lastLook:0;options(true);return true;});
        waveBtn=control(adjust,"波形",.81f,v->{wave=!wave;options(true);});
        zebraBtn=control(adjust,"斑马",.95f,v->chooseZebra());
        buildLooks(deck);
        buildExposure(deck);
        LinearLayout foot=row(true);add(deck,foot,M,dp(150),0);
        mode=text("CinemaDNG   /   4096 × 3072",13,AMBER,true);
        mode.setAutoSizeTextTypeUniformWithConfiguration(9,13,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        mode.setOnClickListener(v->{if(looksOpen())closeLooks();else formats();});mode.setLetterSpacing(.02f);add(foot,mode,M,dp(33),0);
        LinearLayout controls=row(false);add(foot,controls,M,dp(84),0);
        LinearLayout list=row(true);add(list,new Glyph(2),dp(35),dp(32),0);
        libraryLabel=text("素材",11,SOFT,false);add(list,libraryLabel,W,dp(21),0);
        library=list;library.setContentDescription("录制素材");library.setOnClickListener(v->library());
        library.setOnLongClickListener(v->{cleanup();return true;});
        add(controls,list,0,M,1);
        shutter=new ButtonFace();shutter.setContentDescription("开始录制");
        shutter.setOnClickListener(v->record(false));
        shutter.setOnLongClickListener(v->{if(engine!=null&&!engine.busy())record(true);return true;});
        add(controls,shutter,dp(84),dp(84),0);
        LinearLayout choice=row(true);speed=text(rate+"",18,WHITE,true);
        speedLabel=text("FPS  ﹀",10,SOFT,true);
        add(choice,speed,W,dp(32),0);add(choice,speedLabel,W,dp(21),0);
        choice.setContentDescription("选择目标帧率");choice.setOnClickListener(v->rates());
        add(controls,choice,0,M,1);
        guide=text("轻触录制  ·  长按试拍 2 秒",12,SOFT,false);
        guide.setAutoSizeTextTypeUniformWithConfiguration(9,12,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        add(foot,guide,M,dp(32),0);
        renderMode();setContentView(root);
        position=new OrientationEventListener(this){
            @Override public void onOrientationChanged(int d){
                if(d<0)return;
                int o=((d+45)/90*90)%360;
                if(Math.abs((d-o+540)%360-180)<32)orientation=o;
            }
        };
    }
    private static void change(TextView v,String label){
        if(!label.contentEquals(v.getText()))v.setText(label);
    }
    private TextView control(LinearLayout parent,String caption,float factor,View.OnClickListener action){
        TextView t=text(caption,11,WHITE,true);
        t.setAutoSizeTextTypeUniformWithConfiguration(8,11,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        t.setOnClickListener(action);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,dp(37),factor);
        lp.setMargins(dp(2),0,dp(2),0);parent.addView(t,lp);
        return t;
    }
    private void active(TextView b,boolean enabled){
        b.setBackground(fill(enabled?0xff3e3221:0xff212329,9));
        b.setTextColor(enabled?AMBER:WHITE);b.setSelected(enabled);
    }
    private void renderMode(){
        closeLooks();closeExposure();
        view.setVisibility(cine()?View.GONE:View.VISIBLE);
        logView.setVisibility(cine()?View.VISIBLE:View.GONE);
        for(TextView t:new TextView[]{lutBtn,waveBtn,zebraBtn})t.setVisibility(cine()?View.VISIBLE:View.GONE);
        chip.setText(hdrPhoto()?"HDR":photo()?"拍照":cine()?"LOG":"RAW");
        chip.setOnClickListener(v->formats());
        libraryLabel.setText(photo()?"成片":"素材");
        library.setContentDescription(photo()?"查看上一组连拍与传感器报告":"录制素材");
        speedLabel.setText(hdrPhoto()?"张 HDR  ▾":photo()?"张  ▾":"FPS  ﹀");
        ((View)speed.getParent()).setContentDescription(photo()?"选择连拍张数或 HDR 超分":"选择目标帧率");
        shutter.invalidate();
        wbKey.setVisibility(cine()?View.VISIBLE:View.GONE);
        balanceLabel();
        monitor.requestLayout();
        options(false);applyManual();
    }
    private TextView lensKey(LinearLayout parent,String label,boolean isTele){
        TextView key=text(label,14,WHITE,true);
        key.setContentDescription(isTele?"3 倍潜望长焦":"1 倍主摄");
        key.setOnClickListener(v->switchLens(isTele));add(parent,key,dp(42),dp(42),0);
        return key;
    }
    private void styleLenses(){
        for(TextView b:new TextView[]{wideKey,teleKey}){
            boolean selected=(b==teleKey)==tele;
            b.setSelected(selected);b.setTextColor(selected?BG:WHITE);
            b.setBackground(fill(selected?AMBER:Color.TRANSPARENT,24));
        }
    }
    private void switchLens(boolean toTele){
        if(tele==toTele||switching||locked||inUse()||benchMode)return;
        switching=true;tele=toTele;noteUntil=0;captureEv=0;closeExposure();
        styleLenses();detach();logView.balance.clear();loadMatrix();
        ui.postDelayed(()->{
            switching=false;if(active)open();
        },330);
    }
    private String matrixKey(){return tele?"colorMatrix3x":"colorMatrix1x";}
    private void loadMatrix(){
        String value=prefs.getString(matrixKey(),"");
        try{logView.balance.trim=value.isEmpty()?null:RawBalance.parse(value);}
        catch(IllegalArgumentException bad){logView.balance.trim=null;prefs.edit().remove(matrixKey()).apply();}
        balanceLabel();
    }
    private void balanceLabel(){
        boolean fixed=logView.balance.locked(),manual=logView.balance.trim!=null;
        String lock=logView.balance.exposureLocked()?String.format(Locale.US,"灰 %+.2f",logView.balance.exposureEv()):(fixed?"WB 锁":"AWB");
        change(wbKey,lock+(manual?" •":""));
        wbKey.setTextColor(fixed||manual?AMBER:WHITE);
        wbKey.setContentDescription((fixed?"灰卡白平衡已锁定":"自动白平衡")+(manual?"，已启用色卡校正":"，色卡校正未启用")+
            (logView.balance.exposureLocked()?"，灰卡曝光修正 "+lock+" EV":""));
    }
    private boolean canSetColor(){return cine()&&active&&!inUse()&&!locked&&!benchMode&&!switching;}
    private void balanceMenu(){
        if(!canSetColor())return;
        new AlertDialog.Builder(this).setTitle((tele?"3×":"1×")+"  ·  白平衡与曝光")
            .setItems(new String[]{"18% 灰卡 · 白平衡与曝光","中性灰卡 · 仅白平衡","色卡矩阵","清除灰卡 · 恢复自动白平衡"},(d,i)->{
                if(!canSetColor())return;
                if(i<2)cardMenu(i==0);
                else if(i==2)matrixMenu();
                else{logView.balance.clear();balanceLabel();show("灰卡已清除 · 快门与 ISO 模式不变");}
            }).setNegativeButton("取消",null).show();
    }
    private void cardMenu(boolean withExposure){
        String how="把哑光中性灰卡放在与主体相同的光线下，均匀覆盖取景中心小框，避开反光和阴影。保持约两秒。";
        new AlertDialog.Builder(this).setTitle(withExposure?"18% 灰卡标定":"仅校白平衡")
            .setMessage(how+(withExposure?
                "\n\n必须使用 18% 灰卡。取样将锁定当前快门与 ISO、归零拍摄 EV，校正白平衡和灰片亮度。成功后请保持手动曝光，换光线需重测。":
                "\n\n成功后锁定白平衡并移除旧灰卡曝光修正。快门、ISO 和拍摄 EV 不变。"))
            .setPositiveButton(withExposure?"锁定并取样":"取样",(d,i)->{
                if(!canSetColor()||engine==null||!engine.ready||engine.iso<=0||engine.exposure<=0){
                    show("请等待镜头就绪");return;
                }
                closeExposure();closeLooks();
                cardExposure=withExposure;
                if(withExposure){
                    oldCardIso=isoSet;oldCardDen=den;oldCardEv=captureEv;
                    lockOther();captureEv=0;applyManual();
                }
                cardSent=false;sampling=true;sampleAt=SystemClock.elapsedRealtime();
                cardBox.setVisibility(View.VISIBLE);
                show("灰卡覆盖中心方框  ·  保持约两秒");
                ui.postDelayed(sampleCard,1600);
            }).setNegativeButton("取消",null).show();
    }
    private void matrixMenu(){
        EditText input=new EditText(this);
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(512)});
        input.setMinLines(3);input.setMaxLines(5);input.setTextSize(14);
        input.setTypeface(Typeface.MONOSPACE);
        input.setHint("1 0 0\n0 1 0\n0 0 1");
        input.setText(prefs.getString(matrixKey(),""));
        AlertDialog dialog=new AlertDialog.Builder(this)
            .setTitle((tele?"3×":"1×")+"  ·  色卡校正")
            .setMessage("仅粘贴 fit_ccm.py 输出的三行线性 Rec.709 修正矩阵。会写入后续 Log 录像，对这个镜头持续生效。未标定请保留默认。")
            .setView(input).setNegativeButton("取消",null)
            .setNeutralButton("清除校正",(d,i)->{
                if(canSetColor()){prefs.edit().remove(matrixKey()).apply();loadMatrix();show("色卡校正已清除");}
            }).setPositiveButton("应用",null).create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            if(!canSetColor()){dialog.dismiss();return;}
            String s=input.getText().toString().trim();
            try{logView.balance.trim=RawBalance.parse(s);}
            catch(IllegalArgumentException e){input.setError(e.getMessage());return;}
            prefs.edit().putString(matrixKey(),s).apply();balanceLabel();dialog.dismiss();
            show("已应用当前镜头的色卡校正");
        });
    }
    private final Runnable cardPoll=new Runnable(){
        @Override public void run(){
            if(!sampling)return;
            if(logView.balance.waiting()&&SystemClock.elapsedRealtime()-sampleAt<4300){
                ui.postDelayed(this,80);return;
            }
            String message=logView.balance.result();
            cancelSample();balanceLabel();
            if(message==null)message="未取得有效 RAW 帧，请重试";
            show(message);
            if(message.length()>18)Toast.makeText(MainActivity.this,message,Toast.LENGTH_LONG).show();
        }
    };
    private final Runnable sampleCard=()->{
        if(sampling){cardSent=true;logView.balance.request(cardExposure);ui.postDelayed(cardPoll,80);}
    };
    private void cancelSample(){
        sampling=false;ui.removeCallbacks(sampleCard);ui.removeCallbacks(cardPoll);
        boolean committed;
        synchronized(logView.balance){
            committed=cardSent&&logView.balance.accepted();
            logView.balance.cancel();
        }
        cardSent=false;
        if(cardExposure){
            cardExposure=false;
            if(!committed){isoSet=oldCardIso;den=oldCardDen;captureEv=oldCardEv;}
            applyManual();balanceLabel();
        }
        cardBox.setVisibility(View.GONE);
    }
    private void buildLooks(LinearLayout root){
        lookPanel=row(false);lookPanel.setVisibility(View.GONE);
        add(root,lookPanel,M,dp(49),0);
        lookStrip=new HorizontalScrollView(this);
        lookStrip.setHorizontalScrollBarEnabled(false);
        lookStrip.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        add(lookPanel,lookStrip,0,M,1);
        LinearLayout cards=row(false);cards.setPadding(dp(6),0,dp(6),0);
        lookStrip.addView(cards,new FrameLayout.LayoutParams(W,M));
        for(int i:LookCatalog.ORDER){
            final int id=i;
            TextView key=lookKeys[i]=text(NAMES[i],11,WHITE,true);
            key.setContentDescription(NAMES[i]+"，"+NOTES[i]+"，仅监看");
            GradientDrawable swatch=new GradientDrawable(GradientDrawable.Orientation.BL_TR,PALETTES[i]);
            swatch.setCornerRadius(dp(4));swatch.setBounds(0,0,dp(18),dp(22));
            key.setCompoundDrawables(swatch,null,null,null);key.setCompoundDrawablePadding(dp(6));
            key.setPadding(dp(9),0,dp(10),0);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(W,dp(41));lp.setMargins(dp(3),0,dp(3),0);
            cards.addView(key,lp);
            key.setOnClickListener(v->{
                look=id;if(id!=0)lastLook=id;
                options(true);alignLook(false);
            });
        }
        TextView done=text("完成",13,AMBER,true);
        done.setContentDescription("关闭监看风格栏");
        done.setOnClickListener(v->closeLooks());add(lookPanel,done,dp(52),M,0);
    }
    private boolean looksOpen(){return lookPanel!=null&&lookPanel.getVisibility()==View.VISIBLE;}
    private void alignLook(boolean instant){
        lookStrip.post(()->{
            if(!looksOpen())return;
            View selected=lookKeys[look];
            int left=selected.getLeft()-(lookStrip.getWidth()-selected.getWidth())/2;
            if(instant)lookStrip.scrollTo(left,0);else lookStrip.smoothScrollTo(left,0);
        });
    }
    private void markLooks(){
        for(int i=0;i<lookKeys.length;i++){
            TextView key=lookKeys[i];boolean selected=i==look;
            GradientDrawable bg=fill(selected?0xff3e3221:0xff1b1e24,10);
            if(selected)bg.setStroke(dp(1.5f),AMBER);
            key.setBackground(bg);key.setTextColor(selected?AMBER:WHITE);key.setSelected(selected);
        }
        if(looksOpen())change(mode,lookTitle());
    }
    private String lookTitle(){return NAMES[look]+"   ·   "+NOTES[look]+"   /   仅监看";}
    private void chooseLook(){
        if(!cine()||benchMode||sampling)return;
        closeExposure();
        adjust.setVisibility(View.GONE);lookPanel.setVisibility(View.VISIBLE);
        interceptBack(true);
        markLooks();alignLook(true);
    }
    private void closeLooks(){
        if(!looksOpen())return;
        lookPanel.setVisibility(View.GONE);adjust.setVisibility(View.VISIBLE);
    }
    private void options(boolean save){
        if(save&&!benchMode)prefs.edit().putBoolean("wave",wave).putInt("look13",look).putInt("lastLook",lastLook).putInt("zebra",zeb).apply();
        logView.setOptions(profile(),look,wave,zeb);
        if(engine!=null)engine.controls(look,wave,zeb);
        active(lutBtn,look!=0);active(waveBtn,wave);active(zebraBtn,zeb>0);
        change(lutBtn,(look==1?"Soft":look==LookCatalog.STANDARD_709?"Std 709":NAMES[look])+" ▾");
        if(looksOpen())markLooks();
        lutBtn.setContentDescription("监看风格 "+NAMES[look]+"，长按切换灰片");
        waveBtn.setContentDescription(wave?"关闭波形图":"打开波形图");
        boolean rawZebra=zeb==LogMonitor.RAW_ZEBRA;
        change(zebraBtn,rawZebra?"RAW RGB":zeb>0?"斑马 "+zeb:"斑马");
        zebraBtn.setContentDescription(rawZebra?"RAW 三通道 "+LogMonitor.RAW_PERCENT+"% 过曝警示":"选择斑马纹阈值");
    }
    private void chooseZebra(){
        final int[] limits={0,LogMonitor.RAW_ZEBRA,34,39,41,42,56,57,58,59,64,65,70,75,80,85,90,95,100};
        String[] labels=new String[limits.length];int k=0;
        for(int i=0;i<limits.length;i++){
            labels[i]=i==0?"关闭":limits[i]==LogMonitor.RAW_ZEBRA?
                "RAW RGB  ·  各通道 ≥ "+LogMonitor.RAW_PERCENT+"%":limits[i]+"% 及以上"+
                (limits[i]==profile().grayPct()?"    ·   18% 灰":limits[i]==profile().whitePct()?"    ·   90% 白":"");
            if(zeb==limits[i])k=i;
        }
        new AlertDialog.Builder(this).setTitle("斑马纹 · "+profile().label+" 全范围")
            .setSingleChoiceItems(labels,k,(dialog,i)->{zeb=limits[i];options(true);dialog.dismiss();})
            .setNegativeButton("取消",null).show();
    }
    private boolean exposureOpen(){return evPanel!=null&&evPanel.getVisibility()==View.VISIBLE;}
    private void closeExposure(){
        if(!exposureOpen())return;
        evPanel.setVisibility(View.GONE);adjust.setVisibility(View.VISIBLE);
    }
    private void buildExposure(LinearLayout root){
        evPanel=row(false);evPanel.setVisibility(View.GONE);evPanel.setPadding(dp(7),0,dp(7),0);
        add(root,evPanel,M,dp(49),0);
        evReset=text("归零",12,AMBER,true);evReset.setOnClickListener(v->setCaptureEv(0));
        evReset.setContentDescription("重置拍摄曝光补偿为零");add(evPanel,evReset,dp(48),M,0);
        evBar=new SeekBar(this);evBar.setMax(60);evBar.setProgress(30);
        evBar.setSplitTrack(false);evBar.setKeyProgressIncrement(1);
        evBar.setProgressTintList(android.content.res.ColorStateList.valueOf(AMBER));
        evBar.setThumbTintList(android.content.res.ColorStateList.valueOf(AMBER));
        evBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onStartTrackingTouch(SeekBar s){}
            @Override public void onStopTrackingTouch(SeekBar s){s.setProgress(30+captureEv);}
            @Override public void onProgressChanged(SeekBar s,int n,boolean user){
                if(user)setCaptureEv(n-30);
            }
        });
        add(evPanel,evBar,0,M,1);
        evSpeed=text("速度",11,WHITE,true);evSpeed.setOnClickListener(v->speedMenu());
        add(evPanel,evSpeed,dp(67),M,0);
        TextView done=text("完成",12,AMBER,true);
        done.setOnClickListener(v->closeExposure());add(evPanel,done,dp(48),M,0);
    }
    private boolean canChangeEv(){
        return cine()&&!sampling&&!switching&&!benchMode&&engine!=null&&engine.ready&&!engine.saving&&!engine.starting;
    }
    private void toggleExposure(){
        if(exposureOpen()){closeExposure();return;}
        if(!canChangeEv())return;
        closeLooks();adjust.setVisibility(View.GONE);evPanel.setVisibility(View.VISIBLE);
        interceptBack(true);
        updateExposure();
    }
    private int effectiveRate(){
        return engine!=null&&isoSet==0&&engine.speedUnavailable?0:transition;
    }
    private int supportedEv(int n){
        Engine e=engine;
        if(isoSet==0&&effectiveRate()!=0)return Math.min(ExposureControl.METER_MAX,ExposureControl.limit(n));
        if(isoSet==0&&effectiveRate()==0&&e!=null&&e.ready){
            if(e.systemStep<=0)return 0;
            int step=ExposureControl.steps(n,e.systemStep,e.systemLow,e.systemHigh);
            return ExposureControl.limit(Math.round(step*e.systemStep*10));
        }
        return ExposureControl.limit(n);
    }
    private void setCaptureEv(int n){
        if(!canChangeEv())return;
        int next=supportedEv(n);
        if(next!=captureEv){captureEv=next;sendExposure();}
        updateExposure();
    }
    private void sendExposure(){
        if(engine!=null)engine.exposureSettings(isoSet,den,benchMode?0:captureEv,benchMode||cardExposure?0:transition);
    }
    private void updateExposure(){
        int value=benchMode?0:captureEv;
        String label="EV "+LookCatalog.evText(value);
        if(cine()){
            change(info,label+(exposureOpen()?"  ▴":"  ▾"));
            info.setContentDescription("拍摄曝光补偿 "+LookCatalog.evText(value)+" EV，点击调节补偿和速度");
            info.setTextColor(exposureOpen()||value!=0?AMBER:WHITE);
        }
        if(!exposureOpen())return;
        int max=isoSet==0&&effectiveRate()!=0?30+ExposureControl.METER_MAX:60;
        if(evBar.getMax()!=max)evBar.setMax(max);
        if(!evBar.isPressed()&&evBar.getProgress()!=value+30)evBar.setProgress(value+30);
        evBar.setContentDescription("拍摄曝光补偿 "+LookCatalog.evText(value)+" EV");
        evBar.setEnabled(canChangeEv());
        int r=effectiveRate();
        change(evSpeed,"速度·"+(isoSet>0&&r==0?"即时":ExposureControl.LABEL[r])+" ▾");
        evSpeed.setContentDescription("曝光调节速度 "+evSpeed.getText());
    }
    private void speedMenu(){
        if(!canChangeEv())return;
        boolean manual=isoSet>0;
        if(!manual&&engine.speedUnavailable){
            show("当前镜头无法使用 RAW 自动测光");return;
        }
        String[] items={manual?"即时 · 线性增益":"系统 · 相机自动曝光","慢 · 0.5 EV / 秒","中 · 1 EV / 秒","快 · 2 EV / 秒"};
        new AlertDialog.Builder(this).setTitle(manual?"手动 · 快门与 ISO 固定":"自动 · 自定义速度使用 RAW 测光")
            .setSingleChoiceItems(items,effectiveRate(),(d,i)->{
                d.dismiss();if(!canChangeEv())return;
                transition=i;captureEv=supportedEv(captureEv);
                prefs.edit().putInt("exposureRate18",i).apply();
                sendExposure();updateExposure();
            }).setNegativeButton("取消",null).show();
    }
    private void applyManual(){
        boolean manual=isoSet>0&&den>0;
        change(autoBtn,manual?"手动":"自动");active(autoBtn,manual);active(isoBtn,manual);active(shutterBtn,manual);
        autoBtn.setContentDescription(manual?"切换至自动曝光":"切换至手动曝光");
        isoBtn.setContentDescription("选择 ISO 感光度");shutterBtn.setContentDescription("选择快门速度");
        sendExposure();updateExposure();
    }
    private void lockOther(){
        if(isoSet==0)captureEv=0;
        if(isoSet==0)isoSet=engine!=null&&engine.iso>0?Math.max(71,Math.min(6400,engine.iso)):400;
        if(den==0)den=engine!=null&&engine.exposure>0?Math.max(rate,Math.min(10000,(int)Math.round(1e9/engine.exposure))):rate*2;
        if(hdrPhoto())den=Math.min(den,ShiftTiming.HDR_FASTEST);
    }
    private void returnToAuto(){
        isoSet=den=captureEv=0;
        if(logView.balance.exposureLocked()){
            logView.balance.removeExposure();balanceLabel();
            show("已解除灰卡曝光修正 · 保留白平衡");
        }
        applyManual();
    }
    private void toggleAE(){
        if(sampling||benchMode||photo()&&inUse())return;
        if(isoSet==0){lockOther();applyManual();}else returnToAuto();
    }
    private void chooseIso(){
        final int[] values={71,80,100,125,160,200,250,320,400,500,640,800,1000,1250,1600,2000,2500,3200,4000,5000,6400};
        chooseNumber("ISO · 选定后锁定快门",true,values);
    }
    private void chooseShutter(){
        if(photo()){
            chooseNumber(hdrPhoto()?"基准快门  ·  最长一档为 "+(1<<bracketStops)+" 倍时间":"拍照快门  ·  选定后锁定 ISO",
                         false,ShiftTiming.choices(hdrPhoto()));
            return;
        }
        final int[] values=rate==18?new int[]{18,20,24,25,30,36,40,48,50,60,72,80,100,120,125,160,200,250,320,400,500,640,800,1000,2000,4000,8000}:
            rate==24?new int[]{24,25,30,40,48,50,60,80,96,100,120,125,160,200,250,320,400,500,640,800,1000,2000,4000,8000}:
            new int[]{30,40,48,50,60,80,100,120,125,160,200,250,320,400,500,640,800,1000,2000,4000,8000};
        chooseNumber("快门 · 选定后锁定 ISO",false,values);
    }
    private void chooseNumber(String title,boolean gain,int[] values){
        if(sampling||benchMode||photo()&&inUse())return;
        String[] labels=new String[values.length];int selected=-1;
        for(int i=0;i<values.length;i++){
            int n=values[i];
            labels[i]=gain?"ISO  "+n:(n==1?"1 s":"1/"+n+" s")+
                (photo()?(n<30?"   ·   "+shiftCount+" 张约 "+ShiftTiming.estimateSec(shiftCount,ShiftTiming.time(n),bracketStops)+" 秒":""):
                 n==rate*2?"    ·    180°":"");
            if(values[i]==(gain?isoSet:den))selected=i;
        }
        new AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(labels,selected,(d,i)->{
            lockOther();if(gain)isoSet=values[i];else den=values[i];applyManual();d.dismiss();
        }).setNeutralButton("自动曝光",(d,i)->returnToAuto()).setNegativeButton("取消",null).show();
    }
    private int priorIso,priorDen;
    private void confirmTest(){
        if(rate!=30){show("请先在右下角选择 30 fps");return;}
        if(inUse()||engine==null||!engine.ready)return;
        new AlertDialog.Builder(this).setTitle("4K30 · 10 分钟长测")
            .setMessage(String.format(Locale.CHINA,"目标码率 %s，含预留空间需约 %.1f GB。\n",bitrateLabel(),(Take.RESERVE+bitrate.testBytes(rate))/1e9)+
                "临时设为 ISO 400、1/60 秒，开启波形图和 70% 斑马纹，自动切换灰片与 709 LUT。前台写入一个无声 MP4，完成后检查首尾解码并删除测试录像。只保留统计。")
            .setPositiveButton("开始长测",(dialog,i)->{
                if(inUse()||engine==null||!engine.ready||!cine())return;
                benchMode=true;priorIso=isoSet;priorDen=den;
                isoSet=400;den=60;applyManual();
                look=0;wave=true;zeb=70;options(false);
                final Engine current=engine;
                noteUntil=0;
                ui.postDelayed(()->{
                    if(engine==current&&active&&benchMode&&!inUse()&&current.ready&&cine()&&rate==30)
                        current.record(orientation,false,format,true,bitrate);
                    else if(benchMode)leaveTest();
                },900);
            }).setNegativeButton("取消",null).show();
    }
    private void leaveTest(){
        benchMode=false;isoSet=priorIso;den=priorDen;applyManual();
        wave=prefs.getBoolean("wave",false);readLook();zeb=prefs.getInt("zebra",0);
        options(false);
    }
    private void showMovies(){
        ArrayList<String> labels=new ArrayList<>();ArrayList<android.net.Uri> uris=new ArrayList<>();
        try{
            android.net.Uri base=android.provider.MediaStore.Video.Media.getContentUri(
                android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY);
            try(android.database.Cursor c=getContentResolver().query(base,
                new String[]{"_id","_display_name","_size","duration"},
                "relative_path=? AND is_pending=0",new String[]{MovieTake.MOVIES},"date_added DESC")){
                if(c!=null)while(c.moveToNext()){
                    if(!c.getString(1).startsWith("RFLOG_"))continue;
                    labels.add(c.getString(1)+"\n"+clock(c.getLong(3)/1000)+"   ·   "+String.format(Locale.US,"%.1f MiB",c.getLong(2)/1048576.0));
                    uris.add(ContentUris.withAppendedId(base,c.getLong(0)));
                }
            }
        }catch(Exception ex){show("相册读取失败");return;}
        AlertDialog.Builder dlg=new AlertDialog.Builder(this).setTitle("素材  ·  选择影片进行 LUT 回放");
        if(labels.isEmpty())dlg.setMessage("还没有 Log 录像。点按红键开始，长按可保存 2 秒短片。");
        else dlg.setItems(labels.toArray(new String[0]),(d,i)->{
            try{
                String name=labels.get(i).split("\n",2)[0];
                startActivity(new Intent(this,PlaybackActivity.class).setData(uris.get(i))
                        .putExtra("name",name).putExtra("look",look==0?LookCatalog.STANDARD_709:look));
            }catch(Exception ex){show("无法打开回放 · 请在相册打开");}
        });
        dlg.setNeutralButton("历史",(d,i)->openHistory(0)).setPositiveButton("完成",null).show();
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
        if(engine!=null||switching||!active||!permission())return;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        engine=new Engine(this,view,logView,s->ui.post(()->{
            if(active){show(s);if(benchMode)leaveTest();}
        }),rate,cine(),photo(),isoSet,den,tele,profile());options(false);sendExposure();
    }
    @Override protected void onResume(){
        super.onResume();active=true;position.enable();open();ui.removeCallbacks(update);update.run();
    }
    private void detach(){
        cancelSample();
        Engine e=engine;engine=null;if(e!=null)e.close();view.clearFrame();logView.clearFrame();if(benchMode)leaveTest();
    }
    @Override protected void onPause(){
        active=false;position.disable();ui.removeCallbacks(update);detach();super.onPause();
    }
    @Override protected void onDestroy(){
        if(history!=null)history.close();
        super.onDestroy();
    }
    @Override boolean consumeBack(){
        if(exposureOpen()){closeExposure();return true;}
        if(looksOpen()){closeLooks();return true;}
        if(engine!=null&&engine.shift!=null&&engine.saving){show("请等待照片保存完成");return true;}
        if(engine!=null&&engine.recording()){engine.stop();return true;}
        return false;
    }
    private void show(String msg){
        note=msg;noteUntil=SystemClock.elapsedRealtime()+4500;locked=false;
    }
    private void record(boolean trial){
        if(switching||sampling)return;
        Engine e=engine;
        if(e!=null&&(e.saving||e.starting))return;
        if(e==null||!e.error.isEmpty()){retry();return;}
        if((benchMode&&!e.recording())||locked||e.saving||e.starting||!e.ready)return;
        locked=true;ui.postDelayed(()->locked=false,270);
        if(photo()){if(!e.busy()){noteUntil=0;e.startShift(orientation,shiftCount,bracketStops);}return;}
        if(e.recording()){e.stop();return;}
        noteUntil=0;e.record(orientation,trial,format,false,bitrate);
    }
    private static String clock(long seconds){
        return String.format(Locale.US,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60);
    }
    private final Runnable update=new Runnable(){
        @Override public void run(){
            if(!active)return;
            Engine e=engine;Take t=e==null?null:e.take;MovieTake m=e==null?null:e.movie;boolean rec=t!=null||m!=null;
            ShiftShot burst=e==null?null:e.shift;
            boolean busy=e!=null&&(e.saving||e.starting||burst!=null);
            boolean go=e!=null&&e.ready&&!busy;
            long now=SystemClock.elapsedRealtime();
            String err=e==null?"":e.error;
            boolean canSwitch=!switching&&!rec&&!busy&&!benchMode&&!locked&&!sampling;
            wbKey.setEnabled(canSwitch);wbKey.setAlpha(canSwitch?1f:.65f);
            wideKey.setEnabled(canSwitch);teleKey.setEnabled(canSwitch);
            wideKey.setAlpha(canSwitch||!tele?1f:.38f);teleKey.setAlpha(canSwitch||tele?1f:.38f);
            if(go&&prefs.getBoolean("tele13",false)!=tele)prefs.edit().putBoolean("tele13",tele).apply();
            boolean allow=permission();
            interceptBack(looksOpen()||exposureOpen()||rec||burst!=null);
            if(e!=null&&e.thermalHold){
                if((getWindow().getAttributes().flags&WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)!=0){
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    logView.clearFrame();view.clearFrame();
                }
            }
            String state=!allow?"允许相机权限后即可取景\n仅在按下快门后保存素材":
                !err.isEmpty()?err:(!go&&!busy?(tele?"正在打开 3× 长焦…":"正在打开 1× 主摄…"):"");
            if(!state.contentEquals(status.getText()))status.setText(state);
            status.setVisibility(state.isEmpty()?View.GONE:View.VISIBLE);
            access.setVisibility((!allow||!err.isEmpty())&&!busy?View.VISIBLE:View.GONE);
            access.setText(!allow?"允许使用相机":"重试");
            shutter.state(rec,go);
            library.setEnabled(!rec&&!busy);library.setAlpha(rec||busy?.38f:1);
            ((View)speed.getParent()).setEnabled(!rec&&!busy);speed.setText(String.valueOf(photo()?shiftCount:rate));
            boolean stacking=photo()&&burst!=null&&burst.capturing;
            if(stacking)ring.update(burst.motion,burst.saved,burst.target);
            else ring.update(null,0,0);
            String time=clock(rec?Math.max(0,now-e.started)/1000:0);
            if(photo()){
                long required=Take.RESERVE+ShiftShot.space(shiftCount);
                long base=den>0?ShiftTiming.time(den):e==null?0:e.exposure;
                String estimate=ShiftTiming.estimateSec(shiftCount,base,bracketStops)+" s";
                time=burst!=null?burst.count+" / "+burst.target:
                    e!=null&&e.free>0&&e.free<required?"空间不足 · 至少 "+ShiftShot.minimum(shiftCount):
                    "采集约 "+estimate+"  ·  预留 "+ShiftShot.minimum(shiftCount);
            }
            if(!time.contentEquals(timer.getText()))timer.setText(time);
            if(timer.isSelected()!=rec){
                timer.setSelected(rec);timer.setBackground(fill(rec?0xffd72c39:0x96000000,8));
            }
            if(benchMode&&m!=null){
                long sec=(now-e.started)/1000;
                boolean next=sec>=20&&sec<580;
                if(look!=(next?1:0)){look=next?1:0;options(false);}
            }
            long est=budget();
            if(m!=null&&m.requestedBps>0)est=(m.requestedBps+8L*m.fps-1)/(8L*m.fps);
            if(t!=null&&t.saved>2&&format==PixelCodec.JPEG)est=Math.max(1,t.bytesTotal/t.saved);
            long left=e==null?0:Math.max(0,e.free-Take.RESERVE)/est/rate;
            String room=photo()?(e==null||e.free<=0?"需 "+ShiftShot.minimum(shiftCount):"可拍约 "+Math.max(0,e.free-Take.RESERVE)/ShiftShot.space(shiftCount)+" 组"):
                e==null||e.free<=0?"可录  --:--":String.format(Locale.CHINA,"可录约 %02d:%02d",left/60,left%60);
            boolean idle=!rec&&!busy&&!benchMode&&!switching&&!sampling;
            space.setEnabled(idle);
            change(space,idle?room+"  ·  历史":room);
            int value=e!=null&&e.iso>0?e.iso:isoSet;
            String speedText=e!=null&&e.exposure>0?ShiftTiming.seconds(e.exposure):ShiftTiming.label(den);
            boolean slow=photo()&&den>0&&den<30;
            if(burst!=null&&burst.capturing&&burst.confirmedTime>0)
                change(ev,"实拍 ISO "+burst.confirmedIso+"  "+ShiftTiming.seconds(burst.confirmedTime));
            else if(go&&e.exposure>0)change(ev,(slow?"取景 ":"")+"ISO "+value+"  "+speedText);
            else change(ev,"ISO —  1/—");
            change(shutterBtn,den>0?ShiftTiming.label(den):speedText);
            change(isoBtn,"ISO "+(isoSet>0?isoSet:value>0?value:"—"));
            info.setEnabled(cine()&&!benchMode);
            if(cine())updateExposure();
            else{info.setTextColor(WHITE);change(info,t!=null?t.saved+" 帧":"4 : 3");}
            if(photo()){
                change(mode,burst==null?photoName()+"   /   "+shiftCount+" 张 RAW   ·   DNG + JPEG   ▾":
                    burst.capturing?photoName()+"   ·   连拍 "+burst.count+" / "+burst.target:photoName()+"   ·   "+burst.status);
            }else if(exposureOpen()){
                String kind=isoSet>0?"手动 · Log 增益":effectiveRate()==0?"系统自动曝光":"RAW 自动测光";
                change(mode,kind+"   "+LookCatalog.evText(captureEv)+" EV"+(rec&&m!=null?"   ·   "+m.count+" 帧":""));
            }else if(looksOpen())change(mode,lookTitle());
            else if(rec){
                long bytes=m!=null?m.bytes:t.bytesTotal;
                change(mode,String.format(Locale.US,"%s   ·   %.1f fps   /   %.2f GiB",
                    m!=null?m.profile.label+" · "+Math.round(m.requestedBps/1e6)+" Mbps":"DNG",m!=null?m.rate:t.rate,bytes/1073741824.0));
            }else change(mode,cine()?profile().label+"  /  4K HEVC 10bit  ·  "+bitrateLabel()+"  ▾":"CinemaDNG   /   "+PixelCodec.LABELS[format]+"  ▾");
            String line=busy?(e.starting?"正在准备录制…":"正在封装与检查…"):
                m!=null?(m.test?"10 分钟长测  ·  自动清理  ·  点按停止":m.gaps>0?"帧间隔异常  ·  轻触停止":"正在录制灰片  ·  轻触停止"):
                t!=null?(t.bench?"30 秒写盘测速 · 测试帧自动清理":t.gaps>0?"帧间隔异常 · 建议降低帧率":"正在录制  ·  轻触停止"):
                now<noteUntil?note:cine()?(look!=0?NAMES[look]+" 仅监看  ·  录制 "+profile().label:"灰片直看  ·  轻触录制  ·  长按试拍 2 秒"):"轻触录制  ·  长按试拍 2 秒";
            if(looksOpen()&&!busy&&!rec&&go&&now>=noteUntil)line="左右滑动选风格  ·  成片保留 "+profile().label;
            if(exposureOpen()&&!busy&&(m==null||m.gaps==0)){
                line=isoSet>0?(e!=null&&Math.abs(e.appliedLogEv-captureEv*.1)>.04?
                    String.format(Locale.US,"正写入 %+.2f EV · 快门与 ISO 不变",e.appliedLogEv):"快门与 ISO 不变 · 亮度写入 Log 原片"):
                    effectiveRate()!=0?"按 RAW 画面调整 ISO 和快门 · "+ExposureControl.SPEED[effectiveRate()]+" EV/秒":
                    (e==null||e.systemStep<=0||e.systemHigh==e.systemLow?"系统补偿不可用 · 请选自定义速度":
                    "系统自动曝光"+(e.aeReported?String.format(Locale.US,"  ·  回报 %+.1f EV",e.lastAeSteps*e.systemStep):""));
            }
            if(e!=null&&e.speedUnavailable&&transition!=0&&isoSet==0&&cine()&&!benchMode&&!busy&&(m==null||m.gaps==0))
                line="RAW 测光不可用 · 现用系统自动曝光";
            if(photo())line=burst!=null?(burst.capturing?(burst.timing.slow()?
                "已拍 "+Math.max(0,now-e.started)/1000+" 秒  ·  请固定手机  ·  返回可停止":"保持构图  ·  返回可中止连拍"):
                "已存 "+burst.saved+" 张  ·  陀螺仪 "+burst.motion.gyroSamples()+" 点  ·  OIS "+burst.motion.oisSamples()+" 点  ·  请保持前台"):
                now<noteUntil?note:slow?(hdrPhoto()?"最长 "+ShiftTiming.seconds((1<<bracketStops)*ShiftTiming.time(den))+"  ·  ":"")+
                "采集约 "+ShiftTiming.estimateSec(shiftCount,ShiftTiming.time(den),bracketStops)+" 秒  ·  建议用支架":
                hdrPhoto()?"±"+bracketStops+" EV 与基准各 16 张  ·  保持构图  ·  右下角切换":
                "对准静物  ·  点按一次  ·  右下角选张数或 HDR";
            String queue=FusionService.summary();
            if(idle&&!queue.isEmpty()&&now>=noteUntil&&!looksOpen()&&!exposureOpen())
                line="后台 · "+queue+"  ·  可继续拍摄";
            guide.setText(line);guide.setTextColor(rec||burst!=null?AMBER:SOFT);
            ui.postDelayed(this,rec?240:330);
        }
    };
    private long budget(){
        if(photo())return CinemaDng.BYTES;
        if(cine())return bitrate.bytesPerFrame(rate);
        return format==PixelCodec.ORIGINAL?CinemaDng.BYTES:PixelCodec.PACKED+CinemaDng.HEADER;
    }
    private String bitrateLabel(){
        return (bitrate==LogBitrate.AUTO?"自动约 ":"")+Math.round(bitrate.uhdTarget(rate)/1e6)+" Mbps";
    }
    private void bitrates(){
        if(!cine()||inUse()||locked||benchMode||switching)return;
        LogBitrate[] choices=LogBitrate.values();
        String[] labels=new String[choices.length];
        for(int i=0;i<choices.length;i++){
            LogBitrate preset=choices[i];int bps=preset.uhdTarget(rate);
            String label=preset==LogBitrate.AUTO?"自动 · 约 "+Math.round(bps/1e6):Integer.toString(preset.mbps);
            labels[i]=String.format(Locale.CHINA,"%s Mbps   ·   %.2f GB/分",label,bps*60.0/8e9);
        }
        new AlertDialog.Builder(this).setTitle("Log 录像 · 目标码率")
            .setSingleChoiceItems(labels,bitrate.ordinal(),(dlg,i)->{
                dlg.dismiss();
                if(!cine()||inUse()||locked||benchMode||switching)return;
                bitrate=choices[i];prefs.edit().putInt("logBitrateMbps",bitrate.mbps).apply();
                show("目标 "+bitrateLabel()+"  ·  实际码率随画面变化");
            }).setNegativeButton("取消",null).show();
    }
    private void formats(){
        if(exposureOpen()){closeExposure();return;}
        if(inUse()||locked||benchMode||switching)return;
        String[] entries=new String[SHIFT+3];
        entries[SHIFT]="摇摇乐   ·   多帧超分 / HDR 超分";
        entries[SHIFT+1]="通用模式   ·   H.264 / HEVC / 原生 RAW";
        entries[SHIFT+2]="设备检测   ·   查看镜头和编码能力";
        entries[0]="DNG   ·   16 位存储";entries[1]="DNG   ·   紧凑 10 位";entries[2]="DNG   ·   无损 JPEG";
        for(LogProfile p:PROFILES)entries[3+p.ordinal()]=p.description();
        AlertDialog.Builder dialog=new AlertDialog.Builder(this).setTitle("拍摄模式  ·  Log 为 4K 无声 MP4")
            .setSingleChoiceItems(entries,format,
            (dlg,i)->{
                if(inUse()||locked||benchMode){dlg.dismiss();return;}
                if(i==SHIFT+1){dlg.dismiss();DeviceCatalog.switchTo(this,true);return;}
                if(i==SHIFT+2){dlg.dismiss();DeviceCatalog.show(this,"X200s · 专用模式");return;}
                format=i;
                SharedPreferences.Editor editor=prefs.edit().putBoolean("shiftMode19",photo());
                if(!photo())editor.putInt("format13",i);
                editor.apply();dlg.dismiss();
                int target=storedRate();
                if(!photo())den=ShiftTiming.videoDen(den,target);
                if(hdrPhoto())den=Math.min(den,ShiftTiming.HDR_FASTEST);
                if(rate!=target){
                    rate=target;
                    if(engine!=null)engine.changeRate(rate);
                }
                if(engine!=null)engine.select(cine(),photo(),profile());
                if(cine())show(profile().description()+"  ·  中灰约 "+profile().grayPct()+"%");
                else if(photo())show("点右下角选张数或 HDR  ·  点按白色快门拍摄");
                renderMode();
            }).setNegativeButton("取消",null)
            .setNeutralButton(photo()?"拍摄说明":cine()?"10 分钟长测":"写盘测速",(d,which)->{
                if(photo()){photoHelp();return;}
                if(cine()){confirmTest();return;}
                if(engine==null||!engine.ready){show("镜头尚未就绪");return;}
                new AlertDialog.Builder(this).setTitle(PixelCodec.LABELS[format]+"  ·  "+rate+" fps")
                    .setMessage("前台连续拍摄 30 秒。测试帧写入并同步到存储后自动清理，只保留时间表和测速报告。原有素材不受影响。")
                    .setPositiveButton("开始测速",(q,a)->{
                        if(engine!=null&&engine.ready&&engine.take==null&&!engine.saving){
                            noteUntil=0;engine.record(orientation,false,format,true,bitrate);
                        }
                    }).setNegativeButton("取消",null).show();
            });
        if(cine())dialog.setPositiveButton("码率",(d,i)->bitrates());
        dialog.show();
    }
    private String rateText(int n){
        if(n==18)return "18 fps   ·   复古   ·   4K MP4";
        if(cine())return n+" fps   ·   4K   ·   HEVC Main10";
        return n+" fps     "+(format==PixelCodec.JPEG?"随画面变化":"约 "+(budget()*n/1048576)+" MiB / 秒");
    }
    private void rates(){
        if(inUse()||locked||benchMode||switching)return;
        if(photo()){photoModes();return;}
        int[] available=cine()?new int[]{18,24,30}:new int[]{24,30};
        String[] labels=new String[available.length];int selected=0;
        for(int i=0;i<available.length;i++){labels[i]=rateText(available[i]);if(rate==available[i])selected=i;}
        new AlertDialog.Builder(this).setTitle("目标帧率")
            .setSingleChoiceItems(labels,selected,
            (dlg,i)->{
                if(inUse()||locked||benchMode){dlg.dismiss();return;}
                rate=available[i];prefs.edit().putInt(cine()?"logFps":"dngFps",rate).apply();
                if(rate==18)show("复古 18 fps  ·  可试 1/36 秒快门");
                if(den!=0&&den<rate){den=rate;applyManual();}if(engine!=null)engine.changeRate(rate);dlg.dismiss();
            }).setNegativeButton("取消",null).show();
    }
    private void photoModes(){
        String[] names=new String[ShiftBracket.MODES.length];int selected=0;
        for(int i=0;i<names.length;i++){
            int n=ShiftBracket.MODES[i];
            if(n==shiftCount)selected=i;
            names[i]=n+" 张   ·   "+(n==ShiftBracket.HDR?"大光比静物 · HDR ±1 / 2 / 3 EV":n==16?"手持细节":"手持超分")+
                "\n原片与合成 DNG 约 "+(24*n+288)+" MiB";
        }
        new AlertDialog.Builder(this).setTitle("摇摇乐  ·  选择拍摄张数")
            .setSingleChoiceItems(names,selected,(d,i)->{
                d.dismiss();
                if(inUse()||locked||switching||!photo())return;
                int n=ShiftBracket.MODES[i];
                if(n==ShiftBracket.HDR)BracketDialog.choose(this,stops->selectBurst(n,stops));
                else selectBurst(n,bracketStops);
            }).setNeutralButton("说明",(d,i)->photoHelp()).setNegativeButton("取消",null).show();
    }
    private void selectBurst(int n,int stops){
        if(inUse()||locked||switching||!photo())return;
        shiftCount=n;bracketStops=stops;
        prefs.edit().putInt("shiftCount",shiftCount).apply();
        if(hdrPhoto())den=Math.min(den,ShiftTiming.HDR_FASTEST);
        renderMode();
        show((hdrPhoto()?"±"+stops+" EV · 各 16 张":"连拍 "+n+" 张")+"  ·  需至少 "+ShiftShot.minimum(n)+" 空间");
    }
    private void photoHelp(){
        new AlertDialog.Builder(this).setTitle(photoName()+"  ·  "+shiftCount+" 张 RAW")
          .setMessage("选 1× 或 3×，对准有细节的静物，轻点白色快门。保持前台并握稳直到原片存完。后台融合时可继续拍摄，失败可从历史重试。\n\n"+
              "手动快门最慢 1 秒。慢门使用短曝光提高取景流畅度，实拍以所选参数为准。请固定手机。16 / 32 / 64 张为同曝光超分。\n\n"+
              "48 张 HDR 固定 ISO，各档拍 16 张。选择 ±1、±2 或 ±3 EV，最长快门为基准的 2、4 或 8 倍。超出镜头能力时请缩短基准快门或减小范围。\n\n"+
              "合成 8192 × 6144 线性 DNG 和相册 JPEG。默认保留全部原片，点「成片」查看统计或另存合成 DNG。点顶部「历史」管理历次拍摄，长按「成片」可一键清理。当前至少需要 "+ShiftShot.minimum(shiftCount)+" 空间。")
          .setNeutralButton("一键清理",(d,i)->cleanup()).setPositiveButton("知道了",null).show();
    }
    private void cleanup(){
        if(!active||inUse()||locked||benchMode||switching||RawHistory.busy()){
            show("请等待拍摄、保存或清理完成");return;
        }
        history.open();
    }
    private void photoResult(){
        String msg=prefs.getString("shiftSummary","");
        if(msg.isEmpty()){openHistory(0);return;}
        String uri=prefs.getString("shiftPhoto","");
        String path=prefs.getString("shiftFolder","");
        String dng=prefs.getString("shiftDng","");
        if(!path.isEmpty()){
            String queued=FusionService.status(new File(path).getName());
            msg=msg.replace("等待后台融合",queued.isEmpty()?"后台任务未完成，请在历史查看":queued);
            String[] remaining=new File(path).list((dir,name)->name.matches("RAW_[0-9]{2}\\.dng"));
            if(remaining!=null)msg+="\n\n当前剩余 "+remaining.length+" 张连拍原片";
        }
        if(!dng.isEmpty()&&!new File(dng).isFile()){
            msg=msg.replace("已保存合成 Linear DNG","合成 DNG 已清理或移走");
            dng="";
        }
        final String linear=dng;
        AlertDialog.Builder d=new AlertDialog.Builder(this).setTitle("最近一组  ·  摇摇乐")
            .setMessage(msg+"\n\nDNG 和传感器记录请在卸载或清除数据前备份。")
            .setNeutralButton("复制路径",(q,i)->getSystemService(ClipboardManager.class)
                .setPrimaryClip(ClipData.newPlainText("原帧 RAW",path)));
        if(!linear.isEmpty())d.setNegativeButton("另存 DNG",(q,i)->LinearCopy.save(this,new File(linear),this::show));
        else d.setNegativeButton("历史",(q,i)->openHistory(0));
        if(!uri.isEmpty())d.setPositiveButton("查看照片",(q,i)->{
            try{startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(android.net.Uri.parse(uri),"image/jpeg")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));}
            catch(RuntimeException e){show("请从相册 RawFrame 查看");}
        });
        d.show();
    }
    private void openHistory(int filter){
        if(!active||inUse()||locked||benchMode||switching){
            show("请等待拍摄、保存或清理完成");return;
        }
        startActivity(new Intent(this,HistoryActivity.class).putExtra("filter",filter)
            .putExtra("look",look==0?LookCatalog.STANDARD_709:look));
    }
    private void library(){
        if(inUse())return;
        if(photo()){photoResult();return;}
        if(cine()){showMovies();return;}
        openHistory(HistoryLibrary.REELS);
    }
    private final class ButtonFace extends View{
        boolean rec,can,still;
        int frames;
        final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
        ButtonFace(){super(MainActivity.this);}
        void state(boolean r,boolean c){
            if(rec==r&&can==c&&still==photo()&&frames==shiftCount)return;
            rec=r;can=c;still=photo();frames=shiftCount;
            setContentDescription(still?photoName()+"拍摄 "+frames+" 张 RAW 并在手机融合":r?"停止录制":"开始录制，长按试拍两秒");invalidate();
        }
        @Override protected void onDraw(Canvas c){
            float h=getWidth()*.5f;c.translate(h,h);
            paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(dp(3));paint.setColor(can?WHITE:0xff65676e);
            c.drawCircle(0,0,dp(37),paint);paint.setStyle(Paint.Style.FILL);
            paint.setColor(still?(can?WHITE:0xff65676e):(can?RED:0xff783034));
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
