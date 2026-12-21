package lab.x200s.raw;

import android.Manifest;
import android.app.*;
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
import static lab.x200s.raw.DeviceCatalog.*;
import static lab.x200s.raw.PortableCamera.*;

/** Deliberately independent of the native codec, DataSpace API 33 and calibrated X200s views. */
public final class PortableActivity extends Activity implements TextureView.SurfaceTextureListener {
    private static final int BG=0xff090a0c,WHITE=0xfff8f8f6,SOFT=0xffb3b6be,AMBER=0xffffce69,
        RED=0xffff5158,M=ViewGroup.LayoutParams.MATCH_PARENT,W=ViewGroup.LayoutParams.WRAP_CONTENT;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private DeviceCatalog catalog;
    private SharedPreferences prefs;
    private Lens lens;
    private Output photo;
    private PortableVideo.Option movie;
    private LogProfile curve;
    private Output logSource;
    private PortableCamera camera;
    private boolean video,active,switching;
    private int state=OPENING,ev,count=1,degrees,bracketStops=1;
    private String status="";
    private long started;
    private TextureView texture;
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
        if(catalog==null){restart();return;}
        prefs=getSharedPreferences(PREF,0);bracketStops=BracketDialog.read(this);
        lens=catalog.lenses.get(0);
        for(Lens c:catalog.lenses)if(c.key.equals(prefs.getString("lens","")))lens=c;
        video=prefs.getBoolean("video",false);chooseDefaults();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG);SafeArea.bind(this,root);
        LinearLayout top=row(root,50);
        TextView logo=key(top,"原帧 RAW",1.32f,v->about());logo.setTextColor(WHITE);
        mode=key(top,"通用",.8f,v->about());mode.setTextColor(AMBER);
        probe=key(top,"设备检测",1.22f,v->report());
        history=key(top,"历史",.86f,v->startActivity(new Intent(this,HistoryActivity.class)));
        FrameLayout stage=new FrameLayout(this);root.addView(stage,new LinearLayout.LayoutParams(M,0,1));
        texture=new TextureView(this);stage.addView(texture,M,M);
        texture.setSurfaceTextureListener(this);
        texture.setOnTouchListener((v,e)->{
            if(e.getAction()==MotionEvent.ACTION_UP&&camera!=null&&state==READY){
                float[] xy={e.getX(),e.getY()};inverse.mapPoints(xy);
                float x=xy[0]/v.getWidth(),y=xy[1]/v.getHeight();
                if(x<0||x>1||y<0||y>1)return true;
                if(lens.front)x=1-x;
                switch(lens.angle){
                    case 90:camera.focus(y,1-x);break;
                    case 180:camera.focus(1-x,1-y);break;
                    case 270:camera.focus(1-y,x);break;
                    default:camera.focus(x,y);
                }
            }
            return true;
        });
        timer=text("",15,WHITE);timer.setBackground(pill(0xbb111115));
        FrameLayout.LayoutParams p=new FrameLayout.LayoutParams(dp(110),dp(33),Gravity.TOP|Gravity.CENTER_HORIZONTAL);
        p.topMargin=dp(14);stage.addView(timer,p);
        notice=text("",14,WHITE);notice.setBackground(pill(0xbb111115));
        notice.setPadding(dp(12),dp(8),dp(12),dp(8));notice.setMaxLines(4);
        FrameLayout.LayoutParams q=new FrameLayout.LayoutParams(W,W,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);
        q.setMargins(dp(12),0,dp(12),dp(12));stage.addView(notice,q);
        notice.setOnClickListener(v->{if(state==ERROR)reopen();});
        LinearLayout opts=row(root,49);
        lensKey=key(opts,"镜头",1.85f,v->lenses());
        evKey=key(opts,"EV",1,v->exposure());
        extra=key(opts,"单张",1.25f,v->{if(video)profiles();else sequence();});
        format=key(row(root,44),"",1,v->formats());format.setTextColor(AMBER);
        LinearLayout controls=row(root,88);
        stillKey=key(controls,"照片",1,v->switchMode(false));
        shutter=new ButtonFace();controls.addView(shutter,dp(90),dp(86));
        shutter.setOnClickListener(v->shoot());
        videoKey=key(controls,"录像",1,v->switchMode(true));
        help=text("",12,SOFT);help.setPadding(dp(6),0,dp(6),0);root.addView(help,M,dp(38));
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
    private void report(){
        String line=lens.name+"\n"+format.getText()+"\n"+(preview!=null?"预览 "+preview+"\n":"")+status;
        if(camera!=null&&!camera.diagnostic().isEmpty())line+="\n上次回退 · "+camera.diagnostic();
        DeviceCatalog.show(this,line);
    }
    private void about(){
        if(!idle())return;
        AlertDialog.Builder b=new AlertDialog.Builder(this).setTitle("原帧 RAW  ·  通用模式")
            .setMessage("照片 · 点「单张」选择 HDR、超分或 HDR 超分。超分利用手持微位移，适合静止主体，会保留原片。\n\n录像 · 点「SDR」选 RAW 转 Log 或 HDR HLG10。Log 支持 H.264，使用 8 位编码输入。录像无声，取景为相机 SDR。\n\n可用组合由每颗镜头和编码器共同决定。点「设备检测」查看原因，点「历史」查看成片与记录。")
            .setNeutralButton("设备检测",(d,i)->report()).setPositiveButton("完成",null);
        if(catalog.pro)b.setNegativeButton("X200s 专用",(d,i)->DeviceCatalog.switchTo(this,false));
        b.show();
    }
    private void lenses(){
        String[] names=new String[catalog.lenses.size()];
        for(int i=0;i<names.length;i++){
            Lens l=catalog.lenses.get(i);
            names[i]=l.name+"\n"+(l.hasRaw()?l.outputs.get(0).label():"无可读 RAW")+
                (l.video.isEmpty()?"":"  ·  视频");
        }
        new AlertDialog.Builder(this).setTitle("镜头  ·  Camera2 ID 与焦距")
            .setSingleChoiceItems(names,catalog.lenses.indexOf(lens),(d,i)->{
                d.dismiss();lens=catalog.lenses.get(i);chooseDefaults();reopen();
            }).setNegativeButton("取消",null).show();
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
        new AlertDialog.Builder(this).setTitle("录像模式  ·  取景为 SDR").setSingleChoiceItems(names,
            curve!=null?1:movie.hlg?2:0,(d,i)->{
                if(i==1&&logSource==null){toast(lens.logReason());return;}
                if(i==2&&lens.hlg.isEmpty()){toast("该镜头未匹配 HLG10，请查看设备检测");return;}
                d.dismiss();
                if(i==1){logProfiles();return;}
                curve=null;selectMovie(i==2);reopen();
            }).setNegativeButton("取消",null).show();
    }
    private void logProfiles(){
        LogProfile[] curves={LogProfile.RFLOG,LogProfile.SLOG3,LogProfile.SLOG2,LogProfile.VLOG,LogProfile.LOGC3};
        String[] names=new String[curves.length];
        for(int i=0;i<names.length;i++)names[i]=curves[i].description();
        new AlertDialog.Builder(this).setTitle("RAW 转 Log  ·  保留灰片").setItems(names,(d,i)->{
            LogProfile selected=curves[i];
            if(lens.logSources.size()==1){setLog(selected,lens.logSources.get(0));return;}
            String[] sources=new String[lens.logSources.size()];
            for(int j=0;j<sources.length;j++){
                Output o=lens.logSources.get(j);
                int hz=lens.rawRate(o);
                sources[j]=o.label()+(hz>0?"\n传感器声明上限约 "+hz+" fps":"");
            }
            new AlertDialog.Builder(this).setTitle("输入 RAW  ·  帧率以实录为准")
                .setSingleChoiceItems(sources,lens.logSources.indexOf(logSource),(dialog,j)->{
                    dialog.dismiss();setLog(selected,lens.logSources.get(j));
                }).setNegativeButton("取消",null).show();
        }).setNegativeButton("取消",null).show();
    }
    private void setLog(LogProfile selected,Output raw){
        curve=selected;logSource=raw;selectMovie(false);reopen();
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
            for(int i=0;i<labels.length;i++)labels[i]=lens.outputs.get(i).label();
        }
        new AlertDialog.Builder(this).setTitle(video?(curve!=null?curve.label:profileName())+"  ·  无声 MP4":"照片格式与尺寸")
            .setSingleChoiceItems(labels,selected,(d,i)->{
                d.dismiss();
                if(video)movie=choices.get(i);else{photo=lens.outputs.get(i);count=1;}
                reopen();
            }).setNegativeButton("取消",null).show();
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
        String title=(n==48?"HDR 超分 · 选 ±1 / 2 / 3 EV":"超分")+" · "+n+" 张";
        if(!lens.canShift(photo,n))return title+"\n"+(n==48&&!lens.manual?"镜头未开放手动曝光":"请选择兼容的 RAW 尺寸");
        int w=photo.size.getWidth(),h=photo.size.getHeight();
        long bytes=PortableShift.bytes(w,h,n)+(256L<<20);
        return String.format(Locale.CHINA,"%s\n%d × %d  ·  建议预留 %.1f GiB",title,w*2,h*2,
            Math.ceil(bytes*10.0/(1L<<30))/10);
    }
    private void sequence(){
        int[] counts={1,HDR3,-16,-32,-48,-64,8,16,0};
        String hdr=lens.canHdr(photo)?"三张 RAW ±1 EV · 合成 DNG 和 JPEG":
            !photo.raw()&&lens.hasRaw()?"请先切换照片格式为 RAW":lens.hdrReason();
        String[] items={"单张","HDR  ·  "+hdr,shiftLabel(16),shiftLabel(32),shiftLabel(48),shiftLabel(64),
            "连拍 8 张 · 仅原片","连拍 16 张 · 仅原片","持续连拍  ·  再按停止"};
        new AlertDialog.Builder(this).setTitle("照片拍摄模式")
            .setItems(photo.raw()?items:Arrays.copyOf(items,2),(d,i)->{
                if(i==1&&!lens.canHdr(photo)){toast(hdr);return;}
                if(i>=2&&i<=5&&!lens.canShift(photo,-counts[i])){toast(items[i]);return;}
                if(counts[i]==-48){
                    BracketDialog.choose(this,stops->{
                        if(!idle()||video||!lens.canShift(photo,48))return;
                        count=-48;bracketStops=stops;drawControls();
                    });
                }else{count=counts[i];drawControls();}
            }).show();
    }
    private String evTitle(int steps){
        Rational step=lens.info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        return String.format(Locale.US,"EV %+.1f",step==null?0f:steps*step.floatValue());
    }
    private void exposure(){
        Range<Integer> range=lens.info.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        if(range==null||range.getLower().equals(range.getUpper())){toast("该镜头没有曝光补偿档位");return;}
        int a=Math.max(-100,range.getLower()),b=Math.min(100,range.getUpper());
        if(b<a)return;
        String[] labels=new String[b-a+1];for(int i=a;i<=b;i++)labels[i-a]=evTitle(i);
        new AlertDialog.Builder(this).setTitle("曝光补偿").setSingleChoiceItems(labels,ev-a,(d,i)->{
            ev=i+a;d.dismiss();if(camera!=null)camera.ev(ev);drawControls();
        }).show();
    }
    private void transform(){
        if(preview==null||texture.getWidth()==0||texture.getHeight()==0)return;
        float ratio=preview.getWidth()/(float)preview.getHeight();
        if(lens.angle%180!=0)ratio=1/ratio;
        int w=texture.getWidth(),h=texture.getHeight();
        float k=ratio*h/w;
        Matrix m=new Matrix();m.setScale(Math.min(1,k),Math.min(1,1/k),w*.5f,h*.5f);
        m.invert(inverse);texture.setTransform(m);
    }
    private void drawControls(){
        for(View v:new View[]{mode,history,probe,lensKey,evKey,format,extra,stillKey,videoKey})v.setEnabled(idle());
        stillKey.setTextColor(video?SOFT:AMBER);videoKey.setTextColor(video?AMBER:SOFT);
        stillKey.setAlpha(photo==null?.35f:1f);videoKey.setAlpha(movie==null?.35f:1f);
        evKey.setText(evTitle(ev));lensKey.setText(lens.name+" ﹀");
        extra.setText((video?(curve!=null?curve.label:movie.hlg?"HDR HLG":"SDR"):countName())+" ﹀");
        extra.setTextColor((video?curve!=null||movie.hlg:count==HDR3)?AMBER:WHITE);
        format.setText((video?movie.label():photo.label())+"  ﹀");
        help.setText(video?(curve!=null?logSource.label()+" → Log 8 位 · SDR 取景":
            movie.hlg?"HDR HLG10 · BT.2020 · SDR 取景 · 无声 MP4":"点 SDR 选 Log 或 HDR  ·  无声 MP4"):
            count==HDR3?"请持稳 · 0 / −1 / +1 EV · 保留原片与合成 DNG":
            count==-48?"0 / −"+bracketStops+" / +"+bracketStops+" EV · 各 16 张 · 机内超分":
            count<0?"手持稳拍静物 · 保留原片 · 轻微位移用于超分":
            photo.raw()?"点拍摄模式选 HDR、超分或连拍  ·  优先 DNG":"JPEG 保存至相册  ·  原始格式由镜头决定");
        notice.setText(status+(state==ERROR?"\n点此重试，或切换镜头":""));
        notice.setVisibility(status.isEmpty()?View.GONE:View.VISIBLE);
        timer.setVisibility(state==RECORDING?View.VISIBLE:View.GONE);
        shutter.setContentDescription(state==RECORDING||state==CAPTURING?"停止":video?"开始录像":"拍照");
        shutter.setEnabled(state==READY||state==RECORDING||state==CAPTURING||state==ERROR);
        shutter.invalidate();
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
            if(video)movie=clip;else{
                photo=raw;
                if(!photo.raw()||count==HDR3&&!lens.canHdr(photo)
                        ||count<HDR3&&!lens.canShift(photo,-count))count=1;
            }
            if(size!=null){preview=size;transform();}
            state=next;status=msg;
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
        state=OPENING;status="正在切换…";drawControls();
        PortableCamera old=camera;camera=null;
        if(old==null){open();return;}
        switching=true;
        old.replace(()->ui.post(()->{switching=false;open();}));
    }
    private void open(){
        if(!active||camera!=null||switching||!texture.isAvailable())return;
        SurfaceTexture s=texture.getSurfaceTexture();if(s==null)return;
        camera=new PortableCamera(this,s,lens,video&&curve!=null?logSource:photo,video?movie:null,ev,curve,this::changed);
        camera.open();
    }
    private void close(){
        if(camera!=null){camera.close();camera=null;}
        ui.removeCallbacks(tick);
    }
    @Override protected void onResume(){
        super.onResume();if(catalog==null||isFinishing())return;
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){restart();return;}
        active=true;orientation.enable();state=OPENING;status="正在打开镜头…";drawControls();open();
    }
    @Override protected void onPause(){
        active=false;if(orientation!=null)orientation.disable();close();super.onPause();
    }
    @Override public void onBackPressed(){
        if(state==CAPTURING||state==RECORDING)shoot();
        else if(state!=SAVING)super.onBackPressed();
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
