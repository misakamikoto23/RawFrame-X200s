package lab.x200s.raw;

import android.app.AlertDialog;
import android.content.*;
import android.content.res.ColorStateList;
import android.graphics.*;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import java.util.Locale;
import static lab.x200s.raw.MainActivity.*;

/** Playback has its own decoder and display, and never opens a camera or rewrites a clip. */
public final class PlaybackActivity extends BackActivity {
    private final Handler ui=new Handler(Looper.getMainLooper());
    private LinearLayout root,header,panel;
    private FrameLayout stage;
    private TextView status,curve,play,clock,toggle,evValue,resetEv;
    private final TextView[] keys=new TextView[NAMES.length];
    private HorizontalScrollView styles;
    private SeekBar seek,exposure;
    private Uri clip;
    private String name;
    private SharedPreferences prefs;
    private PlaybackView video;
    private MediaPlayer player;
    private LogProfile profile;
    private int look,prior=LookCatalog.STANDARD_709,pos,duration,token;
    private int evTenths,storedEv;
    private boolean draggingEv;
    private boolean resumed,prepared,playing=true,seeking,ended,failed,chrome=true;
    private boolean layoutCheck;
    private boolean tagPending,profileChosen;
    private float aspect;
    private ExportJob export;
    private AlertDialog exporting;
    private TextView exportText;
    private ProgressBar exportBar;
    private String delayedResult;
    private boolean resultOk;
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView label(String value,int size,int color){
        TextView t=new TextView(this);t.setText(value);t.setTextSize(size);t.setTextColor(color);
        t.setSingleLine();t.setEllipsize(TextUtils.TruncateAt.END);t.setGravity(Gravity.CENTER);
        t.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        t.setIncludeFontPadding(false);t.setFontFeatureSettings("tnum");return t;
    }
    private LinearLayout line(){
        LinearLayout box=new LinearLayout(this);box.setGravity(Gravity.CENTER);return box;
    }
    private void item(LinearLayout box,View v,int w,int h,float weight){
        box.addView(v,new LinearLayout.LayoutParams(w,h,weight));
    }
    private TextView button(LinearLayout box,String text,int width,View.OnClickListener listener){
        TextView v=label(text,13,AMBER);v.setOnClickListener(listener);
        item(box,v,dp(width),dp(48),0);return v;
    }
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);
        layoutCheck=getIntent().getBooleanExtra("syntheticLayout",false);
        clip=getIntent().getData();name=getIntent().getStringExtra("name");
        if(!layoutCheck&&(clip==null||!"content".equals(clip.getScheme())||!"media".equals(clip.getAuthority())
                ||name==null||!name.startsWith("RFLOG_"))){finish();return;}
        if(layoutCheck)name="RFLOG_SYNTHETIC_SLOG3_LAYOUT.mp4";
        prefs=getSharedPreferences("movieLooks",MODE_PRIVATE);
        String key=name.toUpperCase(Locale.ROOT);
        profile=LogProfile.SLOG3;
        for(LogProfile p:LogProfile.values())if(key.contains("_"+p.name()+"_"))profile=p;
        int chosen=layoutCheck?LookCatalog.STANDARD_709:
                prefs.getInt(name,getIntent().getIntExtra("look",LookCatalog.STANDARD_709));
        look=chosen>0&&chosen<NAMES.length?chosen:LookCatalog.STANDARD_709;
        storedEv=evTenths=layoutCheck?7:LookCatalog.clampEv(prefs.getInt("ev10:"+name,0));
        if(saved!=null){
            pos=saved.getInt("time",0);playing=saved.getBoolean("playing",true);
            look=saved.getInt("look",look);profile=LogProfile.values()[saved.getInt("profile",profile.ordinal())];
            prior=saved.getInt("prior",prior);
            evTenths=LookCatalog.clampEv(saved.getInt("evTenths",evTenths));
            profileChosen=saved.getBoolean("profileChosen",false);
        }
        if(look>0)prior=look;
        root=line();root.setOrientation(LinearLayout.VERTICAL);root.setBackgroundColor(BG);
        SafeArea.bind(this,root);
        header=line();item(root,header,M,dp(50),0);
        button(header,"返回",49,v->finish());
        curve=label("",14,WHITE);curve.setAutoSizeTextTypeUniformWithConfiguration(10,14,1,android.util.TypedValue.COMPLEX_UNIT_SP);item(header,curve,0,M,1);curve.setOnClickListener(v->profiles());
        button(header,"原片",48,v->external()).setContentDescription("系统播放原片");
        TextView save=button(header,"导出",60,v->confirmExport());
        GradientDrawable amber=new GradientDrawable();amber.setColor(AMBER);amber.setCornerRadius(dp(10));
        save.setBackground(new android.graphics.drawable.InsetDrawable(amber,0,dp(6),0,dp(6)));save.setTextColor(BG);save.setContentDescription("导出带 LUT 的 4K 10 位 MP4 副本");
        LinearLayout.LayoutParams lp=(LinearLayout.LayoutParams)save.getLayoutParams();
        lp.height=dp(48);lp.rightMargin=dp(5);save.setLayoutParams(lp);
        stage=new FrameLayout(this);stage.setBackgroundColor(Color.BLACK);item(root,stage,M,0,1);
        stage.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->resize());
        stage.setOnClickListener(v->showControls(!chrome));
        status=label("正在打开影片…",14,WHITE);status.setSingleLine(false);status.setPadding(dp(20),0,dp(20),0);
        stage.addView(status,new FrameLayout.LayoutParams(M,W,Gravity.CENTER));
        panel=line();panel.setOrientation(LinearLayout.VERTICAL);item(root,panel,M,W,0);
        LinearLayout tools=line();tools.setOrientation(LinearLayout.VERTICAL);item(panel,tools,M,W,0);
        LinearLayout transport=line();item(tools,transport,M,dp(48),0);
        play=button(transport,"暂停",52,v->togglePlay());
        seek=new SeekBar(this);item(transport,seek,0,M,1);seek.setEnabled(false);seek.setMax(1);
        seek.setContentDescription("播放进度");
        clock=label("00:00 / 00:00",11,WHITE);item(transport,clock,W,M,0);clock.setPadding(0,0,dp(12),0);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            public void onStartTrackingTouch(SeekBar b){seeking=true;}
            public void onProgressChanged(SeekBar b,int p,boolean user){if(user)time(p);}
            public void onStopTrackingTouch(SeekBar b){
                seeking=false;
                if(prepared&&player!=null){
                    pos=Math.min(b.getProgress(),Math.max(0,duration-1));ended=false;
                    try{player.seekTo(pos,MediaPlayer.SEEK_CLOSEST);playLabel();}
                    catch(RuntimeException ex){problem("无法定位到选中时间");}
                }
            }
        });
        LinearLayout adjust=exposureRow();item(tools,adjust,M,dp(48),0);
        // In landscape put both sliders beside each other. Use the post-inset
        // width: a cutout or a split window can remove much of the usable area.
        tools.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{
            boolean wide=r-l>=dp(576);
            int direction=wide?LinearLayout.HORIZONTAL:LinearLayout.VERTICAL;
            if(tools.getOrientation()==direction)return;
            tools.setOrientation(direction);
            for(View row:new View[]{transport,adjust})
                row.setLayoutParams(new LinearLayout.LayoutParams(wide?0:M,dp(48),wide?1:0));
        });
        LinearLayout strip=line();item(panel,strip,M,dp(56),0);
        styles=new HorizontalScrollView(this);styles.setHorizontalScrollBarEnabled(false);item(strip,styles,0,M,1);
        LinearLayout row=line();row.setPadding(dp(5),0,dp(5),0);styles.addView(row,new FrameLayout.LayoutParams(W,M));
        for(int i:LookCatalog.ORDER){
            int id=i;
            TextView k=keys[i]=label(NAMES[i],12,WHITE);
            GradientDrawable swatch=new GradientDrawable(GradientDrawable.Orientation.BL_TR,PALETTES[i]);
            swatch.setCornerRadius(dp(4));swatch.setBounds(0,0,dp(19),dp(24));
            k.setCompoundDrawables(swatch,null,null,null);k.setCompoundDrawablePadding(dp(6));
            k.setPadding(dp(9),0,dp(10),0);k.setOnClickListener(v->select(id,true));
            LinearLayout.LayoutParams a=new LinearLayout.LayoutParams(W,dp(48));
            a.setMargins(dp(3),0,dp(3),0);row.addView(k,a);
        }
        toggle=button(strip,"灰片",53,v->select(look==0?prior:0,true));
        toggle.setContentDescription("对比灰片与上次的监看风格");
        setContentView(root);
        select(look,false);playLabel();
        if(layoutCheck){
            LayoutCheck.begin(this,root,header,save,panel,stage,status);
            return;
        }
        tagPending=true;
        new Thread(()->{
            LogProfile tagged=LogTags.read(getContentResolver(),clip);
            ui.post(()->{
                if(isFinishing()||isDestroyed())return;
                if(!profileChosen&&tagged!=null){
                    profile=tagged;select(look,false);
                    curve.setContentDescription("已从 MP4 读取 "+profile.description()+"，点按调整");
                }
                tagPending=false;
                if(resumed&&video==null&&export==null)startVideo();
            });
            try(MediaMetadataRetriever m=new MediaMetadataRetriever()){
                m.setDataSource(this,clip);
                int w=Integer.parseInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                int h=Integer.parseInt(m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                String rotation=m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                int r=rotation==null?0:Integer.parseInt(rotation);
                if(w>0&&h>0)ui.post(()->{
                    if(isFinishing()||isDestroyed())return;
                    aspect=r%180==0?w/(float)h:h/(float)w;resize();
                });
            }catch(Exception ignored){}
        },"Clip dimensions").start();
    }
    /** Draw a bipolar scale under a real SeekBar thumb. Native touch, keyboard
     * and accessibility interaction stay intact. Tick spacing is one stop. */
    private final class ExposureBar extends SeekBar {
        private final Paint ink=new Paint(Paint.ANTI_ALIAS_FLAG);
        ExposureBar(){
            super(PlaybackActivity.this);
            setLayoutDirection(LAYOUT_DIRECTION_LTR);
            setMin(LookCatalog.EV_MIN);setMax(LookCatalog.EV_MAX);setKeyProgressIncrement(1);
            setPadding(dp(14),0,dp(14),0);
            setProgressDrawable(new ColorDrawable(Color.TRANSPARENT));
            setThumbTintList(ColorStateList.valueOf(AMBER));
            ink.setStrokeCap(Paint.Cap.ROUND);
        }
        @Override protected void onDraw(Canvas canvas){
            float x=getPaddingLeft(),end=getWidth()-getPaddingRight(),y=getHeight()*.5f;
            float step=(end-x)/(getMax()-getMin()),center=x-getMin()*step;
            ink.setStrokeWidth(dp(2));ink.setColor(0xff4d5058);
            canvas.drawLine(x,y,end,y,ink);
            ink.setColor(0xff90949c);
            for(int i=getMin();i<=getMax();i+=10){
                float u=center+i*step,h=dp(i==0?6:3);
                canvas.drawLine(u,y-h,u,y+h,ink);
            }
            ink.setColor(AMBER);
            canvas.drawLine(center,y,center+getProgress()*step,y,ink);
            super.onDraw(canvas);
        }
    }
    private LinearLayout exposureRow(){
        LinearLayout row=line();
        evValue=label("",13,WHITE);
        evValue.setAutoSizeTextTypeUniformWithConfiguration(10,13,1,android.util.TypedValue.COMPLEX_UNIT_SP);
        item(row,evValue,dp(74),M,0);
        exposure=new ExposureBar();item(row,exposure,0,M,1);
        exposure.setContentDescription("回放与导出曝光补偿");
        resetEv=button(row,"归零",53,v->{setExposure(0);rememberExposure();});
        resetEv.setContentDescription("曝光补偿归零");
        exposure.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){
            @Override public void onStartTrackingTouch(SeekBar bar){draggingEv=true;}
            @Override public void onProgressChanged(SeekBar bar,int value,boolean user){
                if(!user||look==0)return;
                setExposure(value);
                if(!draggingEv)rememberExposure();
            }
            @Override public void onStopTrackingTouch(SeekBar bar){
                draggingEv=false;rememberExposure();
            }
        });
        return row;
    }
    private void rememberExposure(){
        if(layoutCheck||evTenths==storedEv||prefs==null)return;
        prefs.edit().putInt("ev10:"+name,evTenths).apply();
        storedEv=evTenths;
    }
    private void setExposure(int value){
        evTenths=LookCatalog.clampEv(value);
        boolean active=look!=0;
        int applied=active?evTenths:0;
        String text=active?LookCatalog.evText(applied)+" EV":"EV 关闭";
        evValue.setText(text);evValue.setTextColor(!active?SOFT:applied==0?WHITE:AMBER);
        exposure.setEnabled(active);exposure.setAlpha(active?1f:.35f);
        exposure.setStateDescription(text);
        if(exposure.getProgress()!=applied)exposure.setProgress(applied);
        resetEv.setEnabled(applied!=0);resetEv.setTextColor(applied!=0?AMBER:SOFT);
        if(video!=null)video.setLook(profile,look,applied);
    }
    private void profiles(){
        LogProfile[] choices=LogProfile.values();
        String[] captions=new String[choices.length];
        for(int i=0;i<choices.length;i++)captions[i]=choices[i].description();
        new AlertDialog.Builder(this).setTitle("回放输入曲线 · 不改变原片")
            .setSingleChoiceItems(captions,profile.ordinal(),(d,i)->{
                profileChosen=true;profile=choices[i];curve.setContentDescription("手动输入 "+profile.description());
                select(look,false);d.dismiss();
            }).setNegativeButton("取消",null).show();
    }
    private void select(int id,boolean remember){
        look=id;
        if(look>0){
            prior=look;
            if(remember&&!layoutCheck)prefs.edit().putInt(name,look).apply();
        }
        curve.setText(profile.label+"  ·  "+NAMES[look]+"  ▾");
        toggle.setText(look==0?"还原":"灰片");
        for(int i=0;i<keys.length;i++){
            boolean selected=i==look;
            GradientDrawable bg=new GradientDrawable();bg.setCornerRadius(dp(9));
            bg.setColor(selected?0xff3e3221:0xff202228);if(selected)bg.setStroke(dp(1),AMBER);
            keys[i].setBackground(bg);keys[i].setSelected(selected);keys[i].setTextColor(selected?AMBER:WHITE);
        }
        styles.post(()->{
            View v=keys[look];
            styles.smoothScrollTo(v.getLeft()-(styles.getWidth()-v.getWidth())/2,0);
        });
        setExposure(evTenths);
    }
    private void showControls(boolean visible){
        chrome=visible||failed;header.setVisibility(chrome?View.VISIBLE:View.GONE);
        panel.setVisibility(chrome?View.VISIBLE:View.GONE);
        interceptBack(!chrome||export!=null);
        if(chrome)select(look,false);
    }
    private void confirmExport(){
        if(export!=null||!resumed)return;
        if(look==0){
            Toast.makeText(this,"当前为灰片，请先选一种 LUT",Toast.LENGTH_LONG).show();return;
        }
        if(!prepared||player==null){Toast.makeText(this,"请先等待影片载入",Toast.LENGTH_SHORT).show();return;}
        final int selected=look,ev=evTenths;final LogProfile input=profile;
        if(playing)togglePlay();
        new AlertDialog.Builder(this).setTitle("导出 4K 10 位副本")
            .setMessage(input.label+"  →  "+NAMES[selected]+"\n曝光补偿   "+LookCatalog.evText(ev)+" EV\n\n整段应用曝光补偿和 LUT，保留原始帧率、时长和方向。另存 HEVC Main10 · SDR 到相册 RawFrame，原灰片保持不变。\n\n请保持在此页面，退出或锁屏会取消导出。")
            .setNegativeButton("取消",null).setPositiveButton("另存到相册",(d,i)->startExport(input,selected,ev)).show();
    }
    private void startExport(LogProfile input,int selected,int ev){
        if(!resumed||export!=null||!prepared)return;
        playing=false;stopDecoder();
        LinearLayout box=line();box.setOrientation(LinearLayout.VERTICAL);box.setPadding(dp(24),dp(20),dp(24),dp(4));
        exportText=label("准备 4K 10 位副本",14,WHITE);
        item(box,exportText,M,dp(35),0);
        exportBar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);exportBar.setMax(100);
        item(box,exportBar,M,dp(14),0);
        exporting=new AlertDialog.Builder(this).setTitle(NAMES[selected]+"  ·  "+LookCatalog.evText(ev)+" EV").setView(box).setCancelable(false)
                .setNegativeButton("取消导出",null).create();
        exporting.show();
        root.setKeepScreenOn(true);
        ExportJob j=new ExportJob(this,(pct,text)->ui.post(()->{
            if(export==null||isDestroyed())return;
            exportText.setText(text+"  "+pct+"%");exportBar.setProgress(pct);
        }));
        export=j;
        interceptBack(true);
        exporting.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v->{
            j.stop();exportText.setText("正在取消并清理副本…");v.setEnabled(false);
        });
        new Thread(()->{
            try{
                String file=j.run(clip,input,selected,ev,false);
                String mode=j.report.optString("mode","");
                String path=mode.equals("OES")?"\n使用硬件纹理解码，途中位深由系统决定。":"";
                ui.post(()->endExport(true,"已保存至 Movies / RawFrame\n"+file+"\n\n原始灰片已保留。"+path));
            }catch(Throwable e){
                String msg=e.getMessage();
                ui.post(()->endExport(false,(msg==null?"导出发生错误":msg)+"\n\n原始灰片没有改变。"));
            }
        },"4K LUT export").start();
    }
    private void endExport(boolean success,String text){
        export=null;
        if(isDestroyed()||isFinishing())return;
        interceptBack(!chrome);
        if(exporting!=null)exporting.dismiss();
        exporting=null;root.setKeepScreenOn(false);
        resultOk=success;delayedResult=text;
        if(resumed){
            if(video==null)startVideo();
            else if(player==null)restoreVideo();
            resultDialog();
        }
    }
    private void restoreVideo(){
        token++;
        if(video!=null){video.releaseVideo();video.onPause();stage.removeView(video);video=null;}
        startVideo();
    }
    private void resultDialog(){
        if(delayedResult==null)return;
        new AlertDialog.Builder(this).setTitle(resultOk?"导出完成":"导出未完成")
                .setMessage(delayedResult).setPositiveButton("知道了",null).show();
        delayedResult=null;
    }
    private void external(){
        if(layoutCheck)return;
        try{startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(clip,"video/mp4")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));}
        catch(Exception e){Toast.makeText(this,"系统播放器不可用",Toast.LENGTH_SHORT).show();}
    }
    private void resize(){
        int w=stage.getWidth(),h=stage.getHeight();
        if(video==null||aspect<=0||w<=0||h<=0)return;
        int vw=Math.max(1,Math.min(w,Math.round(h*aspect))),vh=Math.max(1,Math.min(h,Math.round(w/aspect)));
        ViewGroup.LayoutParams p=video.getLayoutParams();
        if(p!=null&&(p.width!=vw||p.height!=vh))video.setLayoutParams(new FrameLayout.LayoutParams(vw,vh,Gravity.CENTER));
    }
    @Override protected void onResume(){
        super.onResume();if(stage==null||layoutCheck)return;
        resumed=true;
        if(export!=null||tagPending)return;
        startVideo();resultDialog();
    }
    private void startVideo(){
        failed=false;
        status.setText("正在打开影片…");status.setVisibility(View.VISIBLE);
        int gen=++token;
        video=new PlaybackView(this,new PlaybackView.Listener(){
            public void surfaceReady(Surface s){
                if(!resumed||token!=gen||failed||export!=null)return;
                if(player!=null){try{player.setSurface(s);}catch(Exception e){problem("画面连接中断");}}
                else prepare(s);
            }
            public void failure(String msg){if(resumed&&token==gen)problem(msg);}
        });
        video.setLook(profile,look,look==0?0:evTenths);
        video.setOnClickListener(v->showControls(!chrome));
        stage.addView(video,0,new FrameLayout.LayoutParams(M,M,Gravity.CENTER));
        resize();video.onResume();
    }
    private void prepare(Surface surface){
        try{
            final MediaPlayer p=new MediaPlayer();player=p;
            p.setSurface(surface);
            p.setOnErrorListener((m,a,b)->{if(m==player)problem("系统解码失败 ("+a+" / "+b+")");return true;});
            p.setOnVideoSizeChangedListener((m,w,h)->{if(m==player&&aspect<=0&&w>0&&h>0){aspect=w/(float)h;resize();}});
            p.setOnCompletionListener(m->{
                if(player!=m)return;
                ended=true;playing=false;pos=duration;seek.setProgress(duration);time(pos);playLabel();
                showControls(true);ui.removeCallbacks(progress);
            });
            p.setOnPreparedListener(m->{
                if(player!=m||!resumed)return;
                try{
                    prepared=true;duration=Math.max(1,m.getDuration());
                    seek.setMax(duration);seek.setEnabled(true);status.setVisibility(View.GONE);
                    if(pos>0||!playing)m.seekTo(Math.min(pos,duration-1),MediaPlayer.SEEK_CLOSEST);
                    if(playing)m.start();
                    playLabel();ui.removeCallbacks(progress);progress.run();
                }catch(Exception e){problem("影片启动失败");}
            });
            p.setDataSource(this,clip);
            p.prepareAsync();
        }catch(Exception ex){problem("无法加载这段影片");}
    }
    private void playLabel(){
        play.setText(ended?"重播":playing?"暂停":"播放");
        root.setKeepScreenOn(prepared&&playing);
    }
    private void togglePlay(){
        if(!prepared||player==null)return;
        try{
            if(playing){player.pause();playing=false;}
            else{
                if(ended){pos=0;player.seekTo(0,MediaPlayer.SEEK_CLOSEST);ended=false;}
                player.start();playing=true;
            }
            playLabel();ui.removeCallbacks(progress);progress.run();
        }catch(RuntimeException e){problem("播放状态异常");}
    }
    private static String stamp(int ms){return String.format(Locale.US,"%02d:%02d",ms/60000,ms/1000%60);}
    private void time(int p){clock.setText(stamp(p)+" / "+stamp(duration));}
    private final Runnable progress=new Runnable(){
        public void run(){
            if(!resumed||player==null||!prepared||ended)return;
            try{
                if(!seeking){pos=player.getCurrentPosition();time(pos);seek.setProgress(pos);}
                if(playing)ui.postDelayed(this,225);
            }catch(RuntimeException e){problem("无法获取播放进度");}
        }
    };
    private void problem(String text){
        if(failed)return;failed=true;showControls(true);stopDecoder();
        status.setText(text+"\n可点右上角「原片」查看原始灰片");status.setVisibility(View.VISIBLE);
    }
    private void stopDecoder(){
        MediaPlayer p=player;player=null;
        ui.removeCallbacks(progress);
        if(p!=null){
            if(prepared&&!ended)try{pos=p.getCurrentPosition();}catch(RuntimeException ignored){}
            p.release();
        }
        prepared=false;seeking=false;seek.setEnabled(false);root.setKeepScreenOn(false);
    }
    @Override protected void onPause(){
        resumed=false;token++;draggingEv=false;rememberExposure();
        if(export!=null)export.stop();
        if(stage!=null){
            stopDecoder();
            if(video!=null){
                video.releaseVideo();video.onPause();stage.removeView(video);video=null;
            }
        }
        super.onPause();
    }
    @Override protected void onSaveInstanceState(Bundle b){
        super.onSaveInstanceState(b);if(profile==null)return;
        b.putInt("look",look);b.putInt("time",pos);b.putBoolean("playing",playing);b.putInt("profile",profile.ordinal());
        b.putBoolean("profileChosen",profileChosen);
        b.putInt("prior",prior);b.putInt("evTenths",evTenths);
    }
    @Override boolean consumeBack(){
        if(export!=null){export.stop();return true;}
        if(!chrome){showControls(true);return true;}
        return false;
    }
}
