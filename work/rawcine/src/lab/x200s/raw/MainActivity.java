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
    private LogMonitor logView;
    private TextView chip,lutBtn,waveBtn,zebraBtn,autoBtn,isoBtn,shutterBtn;
    private boolean wave,benchMode,tele,switching;
    private TextView wideKey,teleKey;
    private int look,lastLook=1;
    static final String[] NAMES=LookCatalog.NAMES;
    private static final String[] NOTES={"原始 Log 亮度","自然还原 · 柔和高光","冷影暖光 · 柔黑","明暗分明 · 银灰","通透日光 · 浅青","冷影暖肤 · 立体","蓝紫灯光 · 深黑","低饱和 · 冷钢色","柔粉肤色 · 奶油白","浓郁红绿 · 深黑","日光柔肤 · 青绿阴影","夜色蓝影 · 暖灯","深黑 · 冷暖分离","5203 日光负片模拟","5219 钨光负片模拟","64 日光反转片模拟"};
    static final int[][] PALETTES={
        {0xff5d6065,0xff8a8d90,0xffb9bcc0},{0xff273642,0xff7c957b,0xfff2d397},
        {0xff284854,0xffbf8253,0xffffe6ba},{0xff16171b,0xff8c8d8f,0xfffafafa},
        {0xff5bb8c3,0xffccecd9,0xffffefd4},{0xff005b6d,0xffbd784c,0xffffc276},
        {0xff08cedc,0xff4422bc,0xffff419c},{0xff324354,0xff8c9eac,0xffe0e7ec},
        {0xffbb6963,0xfff6b292,0xffffeddd},{0xff075346,0xffaea047,0xffde4032},
        {0xff53776c,0xffd59e72,0xffffecd7},{0xff1e345c,0xff789599,0xfff4bb7b},
        {0xff11202a,0xffb65c46,0xffffe5bb},{0xff295c68,0xffbea078,0xfff9edd6},
        {0xff102142,0xff738685,0xffffb87b},{0xff182b51,0xffba392a,0xffedc55f}};
    private LinearLayout adjust,lookPanel;
    private HorizontalScrollView lookStrip;
    private final TextView[] lookKeys=new TextView[NAMES.length];
    private static final LogProfile[] PROFILES=LogProfile.values();
    private LogProfile profile(){return cine()?PROFILES[format-3]:LogProfile.SLOG3;}
    private void readLook(){
        look=Math.max(0,Math.min(NAMES.length-1,prefs.getInt("look13",prefs.getBoolean("lut",false)?1:0)));
        lastLook=look==0?Math.max(1,Math.min(NAMES.length-1,prefs.getInt("lastLook",1))):look;
    }
    private int storedRate(){
        int n=prefs.getInt(cine()?"logFps":"dngFps",prefs.getInt("fps",30));
        return n==24||(n==18&&cine())?n:30;
    }
    private int zeb,isoSet,den;
    private boolean cine(){return format>=3;}
    private boolean inUse(){return engine!=null&&engine.busy();}
    private static boolean cleaned;
    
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
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        prefs=getSharedPreferences("raw",MODE_PRIVATE);
        format=prefs.getInt("format13",prefs.getInt("format12",3));
        if(format<0||format>=3+PROFILES.length)format=3;
        tele=prefs.getBoolean("tele13",false);rate=storedRate();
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
        add(header,tag,dp(35),dp(18),0);
        space=text("可录  --:--",12,SOFT,true);space.setGravity(Gravity.CENTER_VERTICAL|Gravity.END);
        space.setPadding(0,0,dp(7),0);add(header,space,0,M,1);
        grid=new Glyph(1);grid.setContentDescription("切换九宫格");add(header,grid,dp(48),dp(48),0);
        grid.setOnClickListener(v->{showGrid=!showGrid;view.setGrid(showGrid);logView.setGrid(showGrid);grid.invalidate();
            prefs.edit().putBoolean("grid",showGrid).apply();});
        FrameLayout stage=new FrameLayout(this){
            @Override protected void onMeasure(int ws,int hs){
                int width=MeasureSpec.getSize(ws),height=MeasureSpec.getSize(hs);
                int w=cine()?Math.min(width,height*9/16):Math.min(width,height*3/4);
                if(monitor!=null){
                    monitor.getLayoutParams().width=w;monitor.getLayoutParams().height=cine()?w*16/9:w*4/3;
                }
                super.onMeasure(ws,hs);
            }
        };
        add(root,stage,M,0,1);
        monitor=new FrameLayout(this);stage.addView(monitor,place(M,M,Gravity.CENTER,0));
        view=new LiveView(this);view.setGrid(showGrid);
        view.setFocusListener((x,y)->{if(engine!=null)engine.focus(x,y);});
        monitor.addView(view,place(M,M,Gravity.CENTER,0));
        logView=new LogMonitor(this);
        logView.setGrid(showGrid);
        logView.setFocusListener((x,y)->{if(engine!=null)engine.focus(x,y);});
        monitor.addView(logView,place(M,M,Gravity.CENTER,0));
        for(int i=0;i<2;i++){
            View fade=new View(this);
            fade.setBackground(new GradientDrawable(i==0?GradientDrawable.Orientation.TOP_BOTTOM:
                GradientDrawable.Orientation.BOTTOM_TOP,new int[]{0x85000000,0x00000000}));
            monitor.addView(fade,place(M,dp(76),i==0?Gravity.TOP:Gravity.BOTTOM,0));
        }
        timer=text("00:00:00",14,WHITE,true);timer.setLetterSpacing(.05f);timer.setBackground(fill(0x96000000,8));
        monitor.addView(timer,place(dp(98),dp(29),Gravity.TOP|Gravity.CENTER_HORIZONTAL,13));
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
        for(TextView t:new TextView[]{ev,info})
            t.setAutoSizeTextTypeUniformWithConfiguration(8,11,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        LinearLayout prompt=row(true);monitor.addView(prompt,place(M,W,Gravity.CENTER,12));
        status=text("",14,SOFT,false);status.setSingleLine(false);status.setMaxLines(4);
        add(prompt,status,M,W,0);access=text("允许使用相机",14,BG,true);access.setBackground(fill(AMBER,25));
        access.setOnClickListener(v->retry());access.setVisibility(View.GONE);
        LinearLayout.LayoutParams ap=new LinearLayout.LayoutParams(dp(160),dp(46));ap.topMargin=dp(18);
        prompt.addView(access,ap);
        adjust=row(false);adjust.setPadding(dp(8),0,dp(8),0);
        add(root,adjust,M,dp(49),0);
        autoBtn=control(adjust,"自动",.78f,v->toggleAE());
        shutterBtn=control(adjust,"1/60",1.03f,v->chooseShutter());
        isoBtn=control(adjust,"ISO 400",1.25f,v->chooseIso());
        lutBtn=control(adjust,"灰片",1.02f,v->chooseLook());
        lutBtn.setOnLongClickListener(v->{look=look==0?lastLook:0;options(true);return true;});
        waveBtn=control(adjust,"波形",.81f,v->{wave=!wave;options(true);});
        zebraBtn=control(adjust,"斑马",.95f,v->chooseZebra());
        buildLooks(root);
        LinearLayout foot=row(true);add(root,foot,M,dp(150),0);
        mode=text("CinemaDNG   /   4096 × 3072",13,AMBER,true);
        mode.setOnClickListener(v->{if(looksOpen())closeLooks();else formats();});mode.setLetterSpacing(.02f);add(foot,mode,M,dp(33),0);
        LinearLayout controls=row(false);add(foot,controls,M,dp(84),0);
        LinearLayout list=row(true);add(list,new Glyph(2),dp(35),dp(32),0);
        add(list,text("素材",11,SOFT,false),W,dp(21),0);
        library=list;library.setContentDescription("录制素材");library.setOnClickListener(v->library());
        add(controls,list,0,M,1);
        shutter=new ButtonFace();shutter.setContentDescription("开始录制");
        shutter.setOnClickListener(v->record(false));
        shutter.setOnLongClickListener(v->{if(engine!=null&&!engine.busy())record(true);return true;});
        add(controls,shutter,dp(84),dp(84),0);
        LinearLayout choice=row(true);speed=text(rate+"",18,WHITE,true);
        add(choice,speed,W,dp(32),0);add(choice,text("FPS  ﹀",10,SOFT,true),W,dp(21),0);
        choice.setContentDescription("选择目标帧率");choice.setOnClickListener(v->rates());
        add(controls,choice,0,M,1);
        guide=text("轻触录制  ·  长按试拍 2 秒",12,SOFT,false);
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
        closeLooks();
        view.setVisibility(cine()?View.GONE:View.VISIBLE);
        logView.setVisibility(cine()?View.VISIBLE:View.GONE);
        for(TextView t:new TextView[]{lutBtn,waveBtn,zebraBtn})t.setVisibility(cine()?View.VISIBLE:View.GONE);
        chip.setText(cine()?"LOG":"RAW");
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
        switching=true;tele=toTele;noteUntil=0;
        styleLenses();detach();
        ui.postDelayed(()->{
            switching=false;if(active)open();
        },330);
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
        if(!cine()||benchMode)return;
        adjust.setVisibility(View.GONE);lookPanel.setVisibility(View.VISIBLE);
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
        change(lutBtn,(look==1?"709":NAMES[look])+" ▾");
        if(looksOpen())markLooks();
        lutBtn.setContentDescription("监看风格 "+NAMES[look]+"，长按切换灰片");
        waveBtn.setContentDescription(wave?"关闭波形图":"打开波形图");
        change(zebraBtn,zeb>0?"斑马 "+zeb:"斑马");
        zebraBtn.setContentDescription("选择斑马纹阈值");
    }
    private void chooseZebra(){
        final int[] limits={0,34,39,41,42,56,57,58,59,65,70,75,80,85,90,95,100};
        String[] labels=new String[limits.length];int k=0;
        for(int i=0;i<limits.length;i++){
            labels[i]=i==0?"关闭":limits[i]+"% 及以上"+
                (limits[i]==profile().grayPct()?"    ·   18% 灰":limits[i]==profile().whitePct()?"    ·   90% 白":"");
            if(zeb==limits[i])k=i;
        }
        new AlertDialog.Builder(this).setTitle("斑马纹 · "+profile().label+" 全范围")
            .setSingleChoiceItems(labels,k,(dialog,i)->{zeb=limits[i];options(true);dialog.dismiss();})
            .setNegativeButton("取消",null).show();
    }
    private void applyManual(){
        boolean manual=isoSet>0&&den>0;
        change(autoBtn,manual?"手动":"自动");active(autoBtn,manual);active(isoBtn,manual);active(shutterBtn,manual);
        autoBtn.setContentDescription(manual?"切换至自动曝光":"切换至手动曝光");
        isoBtn.setContentDescription("选择 ISO 感光度");shutterBtn.setContentDescription("选择快门速度");
        if(engine!=null)engine.manual(isoSet,den);
    }
    private void lockOther(){
        if(isoSet==0)isoSet=engine!=null&&engine.iso>0?Math.max(71,Math.min(6400,engine.iso)):400;
        if(den==0)den=engine!=null&&engine.exposure>0?Math.max(rate,Math.min(10000,(int)Math.round(1e9/engine.exposure))):rate*2;
    }
    private void toggleAE(){
        if(isoSet==0)lockOther();else isoSet=den=0;
        applyManual();
    }
    private void chooseIso(){
        final int[] values={71,80,100,125,160,200,250,320,400,500,640,800,1000,1250,1600,2000,2500,3200,4000,5000,6400};
        chooseNumber("ISO · 选定后锁定快门",true,values);
    }
    private void chooseShutter(){
        final int[] values=rate==18?new int[]{18,20,24,25,30,36,40,48,50,60,72,80,100,120,125,160,200,250,320,400,500,640,800,1000,2000,4000,8000}:
            rate==24?new int[]{24,25,30,40,48,50,60,80,96,100,120,125,160,200,250,320,400,500,640,800,1000,2000,4000,8000}:
            new int[]{30,40,48,50,60,80,100,120,125,160,200,250,320,400,500,640,800,1000,2000,4000,8000};
        chooseNumber("快门 · 选定后锁定 ISO",false,values);
    }
    private void chooseNumber(String title,boolean gain,int[] values){
        String[] labels=new String[values.length];int selected=-1;
        for(int i=0;i<values.length;i++){
            labels[i]=gain?"ISO  "+values[i]:"1/"+values[i]+" s"+(values[i]==rate*2?"    ·    180°":"");
            if(values[i]==(gain?isoSet:den))selected=i;
        }
        new AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(labels,selected,(d,i)->{
            lockOther();if(gain)isoSet=values[i];else den=values[i];applyManual();d.dismiss();
        }).setNeutralButton("自动曝光",(d,i)->{isoSet=den=0;applyManual();}).setNegativeButton("取消",null).show();
    }
    private int priorIso,priorDen;
    private void confirmTest(){
        if(rate!=30){show("请先在右下角选择 30 fps");return;}
        if(inUse()||engine==null||!engine.ready)return;
        new AlertDialog.Builder(this).setTitle("4K30 · 10 分钟长测")
            .setMessage("临时设为 ISO 400、1/60 秒，开启波形图和 70% 斑马纹，自动切换灰片与 709 LUT。前台写入一个无声 MP4，完成后检查首尾解码并删除测试录像。只保留统计。")
            .setPositiveButton("开始长测",(dialog,i)->{
                if(inUse()||engine==null||!engine.ready||!cine())return;
                benchMode=true;priorIso=isoSet;priorDen=den;
                isoSet=400;den=60;applyManual();
                look=0;wave=true;zeb=70;options(false);
                final Engine current=engine;
                noteUntil=0;
                ui.postDelayed(()->{
                    if(engine==current&&active&&benchMode&&!inUse()&&current.ready&&cine()&&rate==30)
                        current.record(orientation,false,format,true);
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
                        .putExtra("name",name).putExtra("look",look==0?1:look));
            }catch(Exception ex){show("无法打开回放 · 请在相册打开");}
        });
        dlg.setPositiveButton("完成",null).show();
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
        }),rate,cine(),isoSet,den,tele,profile());options(false);
    }
    @Override protected void onResume(){
        super.onResume();active=true;position.enable();open();ui.removeCallbacks(update);update.run();
    }
    private void detach(){
        Engine e=engine;engine=null;if(e!=null)e.close();view.clearFrame();logView.clearFrame();if(benchMode)leaveTest();
    }
    @Override protected void onPause(){
        active=false;position.disable();ui.removeCallbacks(update);detach();super.onPause();
    }
    @Override public void onBackPressed(){
        if(looksOpen()){closeLooks();return;}
        if(engine!=null&&engine.recording())engine.stop();else super.onBackPressed();
    }
    private void show(String msg){
        note=msg;noteUntil=SystemClock.elapsedRealtime()+4500;locked=false;
    }
    private void record(boolean trial){
        if(switching)return;
        Engine e=engine;
        if(e!=null&&(e.saving||e.starting))return;
        if(e==null||!e.error.isEmpty()){retry();return;}
        if((benchMode&&!e.recording())||locked||e.saving||e.starting||!e.ready)return;
        locked=true;ui.postDelayed(()->locked=false,270);
        if(e.recording()){e.stop();return;}
        noteUntil=0;e.record(orientation,trial,format,false);
    }
    private static String clock(long seconds){
        return String.format(Locale.US,"%02d:%02d:%02d",seconds/3600,seconds/60%60,seconds%60);
    }
    private final Runnable update=new Runnable(){
        @Override public void run(){
            if(!active)return;
            Engine e=engine;Take t=e==null?null:e.take;MovieTake m=e==null?null:e.movie;boolean rec=t!=null||m!=null;
            boolean busy=e!=null&&(e.saving||e.starting);
            boolean go=e!=null&&e.ready&&!busy;
            long now=SystemClock.elapsedRealtime();
            String err=e==null?"":e.error;
            boolean canSwitch=!switching&&!rec&&!busy&&!benchMode&&!locked;
            wideKey.setEnabled(canSwitch);teleKey.setEnabled(canSwitch);
            wideKey.setAlpha(canSwitch||!tele?1f:.38f);teleKey.setAlpha(canSwitch||tele?1f:.38f);
            if(go&&prefs.getBoolean("tele13",false)!=tele)prefs.edit().putBoolean("tele13",tele).apply();
            boolean allow=permission();
            if(e!=null&&e.thermalHold){
                if((getWindow().getAttributes().flags&WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)!=0){
                    getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    logView.clearFrame();view.clearFrame();
                }
            }
            String state=!allow?"允许相机权限后即可取景\n仅在按下录制键后保存素材":
                !err.isEmpty()?err:(!go&&!busy?(tele?"正在打开 3× 长焦…":"正在打开 1× 主摄…"):"");
            if(!state.contentEquals(status.getText()))status.setText(state);
            status.setVisibility(state.isEmpty()?View.GONE:View.VISIBLE);
            access.setVisibility((!allow||!err.isEmpty())&&!busy?View.VISIBLE:View.GONE);
            access.setText(!allow?"允许使用相机":"重试");
            shutter.state(rec,go);
            library.setEnabled(!rec&&!busy);library.setAlpha(rec||busy?.38f:1);
            ((View)speed.getParent()).setEnabled(!rec&&!busy);speed.setText(String.valueOf(rate));
            String time=clock(rec?Math.max(0,now-e.started)/1000:0);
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
            if(t!=null&&t.saved>2&&format==PixelCodec.JPEG)est=Math.max(1,t.bytesTotal/t.saved);
            long left=e==null?0:Math.max(0,e.free-Take.RESERVE)/est/rate;
            space.setText(e==null||e.free<=0?"可录  --:--":String.format(Locale.CHINA,"可录约 %02d:%02d",left/60,left%60));
            int value=e!=null&&e.iso>0?e.iso:isoSet;
            int speedN=e!=null&&e.exposure>0?(int)Math.round(1e9/e.exposure):den;
            if(go&&e.exposure>0)change(ev,"ISO "+value+"  1/"+speedN);else change(ev,"ISO —  1/—");
            change(shutterBtn,"1/"+(den>0?den:speedN>0?speedN:"—"));
            change(isoBtn,"ISO "+(isoSet>0?isoSet:value>0?value:"—"));
            change(info,m!=null?m.count+" 帧":t!=null?t.saved+" 帧":cine()?"UHD 10bit":"4 : 3");
            if(looksOpen())change(mode,lookTitle());
            else if(rec){
                long bytes=m!=null?m.bytes:t.bytesTotal;
                change(mode,String.format(Locale.US,"%s   ·   %.1f fps   /   %.2f GiB",
                    m!=null?m.profile.label:"DNG",m!=null?m.rate:t.rate,bytes/1073741824.0));
            }else change(mode,cine()?profile().label+"    /    4K   ·   HEVC 10bit   ▾":"CinemaDNG   /   "+PixelCodec.LABELS[format]+"  ▾");
            String line=busy?(e.starting?"正在准备录制…":"正在封装与检查…"):
                m!=null?(m.test?"10 分钟长测  ·  自动清理  ·  点按停止":m.gaps>0?"帧间隔异常  ·  轻触停止":"正在录制灰片  ·  轻触停止"):
                t!=null?(t.bench?"30 秒写盘测速 · 测试帧自动清理":t.gaps>0?"帧间隔异常 · 建议降低帧率":"正在录制  ·  轻触停止"):
                now<noteUntil?note:cine()?(look!=0?NAMES[look]+" 仅监看  ·  录制 "+profile().label:"灰片直看  ·  轻触录制  ·  长按试拍 2 秒"):"轻触录制  ·  长按试拍 2 秒";
            if(looksOpen()&&!busy&&!rec&&go)line="左右滑动选风格  ·  成片保留 "+profile().label;
            guide.setText(line);guide.setTextColor(rec?AMBER:SOFT);
            ui.postDelayed(this,rec?240:330);
        }
    };
    private long budget(){
        if(cine())return 250000L;
        return format==PixelCodec.ORIGINAL?CinemaDng.BYTES:PixelCodec.PACKED+CinemaDng.HEADER;
    }
    private void formats(){
        if(inUse()||locked||benchMode||switching)return;
        String[] entries=new String[3+PROFILES.length];
        entries[0]="DNG   ·   16 位存储";entries[1]="DNG   ·   紧凑 10 位";entries[2]="DNG   ·   无损 JPEG";
        for(LogProfile p:PROFILES)entries[3+p.ordinal()]=p.description();
        new AlertDialog.Builder(this).setTitle("录制格式  ·  Log 为 4K 无声 MP4")
            .setSingleChoiceItems(entries,format,
            (dlg,i)->{
                if(inUse()||locked||benchMode){dlg.dismiss();return;}
                format=i;prefs.edit().putInt("format13",i).apply();dlg.dismiss();
                int target=storedRate();
                if(rate!=target){
                    rate=target;
                    if(den>0&&den<rate)den=rate;
                    if(engine!=null)engine.changeRate(rate);
                }
                if(engine!=null)engine.select(cine(),profile());
                if(cine())show(profile().description()+"  ·  中灰约 "+profile().grayPct()+"%");
                renderMode();
            }).setNegativeButton("取消",null)
            .setNeutralButton(cine()?"10 分钟长测":"写盘测速",(d,which)->{
                if(cine()){confirmTest();return;}
                if(engine==null||!engine.ready){show("镜头尚未就绪");return;}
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
        if(n==18)return "18 fps   ·   复古   ·   4K MP4";
        if(cine())return n+" fps   ·   4K   ·   HEVC Main10";
        return n+" fps     "+(format==PixelCodec.JPEG?"随画面变化":"约 "+(budget()*n/1048576)+" MiB / 秒");
    }
    private void rates(){
        if(inUse()||locked||benchMode||switching)return;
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
    private void library(){
        if(inUse())return;
        if(cine()){showMovies();return;}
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
