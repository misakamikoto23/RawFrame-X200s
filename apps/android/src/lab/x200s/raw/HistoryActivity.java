package lab.x200s.raw;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import org.json.JSONObject;
import static lab.x200s.raw.HistoryLibrary.*;
import static lab.x200s.raw.MediaNames.LOG;
import static lab.x200s.raw.MediaNames.DOWNLOAD;
import static lab.x200s.raw.MainActivity.*;

/** Browsing pauses the camera. Filesystem and MediaStore work stays off the UI thread. */
public final class HistoryActivity extends BackActivity {
    private static final String[] TABS={"全部","照片","视频","CinemaDNG","导出与副本","有记录"};
    private final ExecutorService io=Executors.newSingleThreadExecutor(),thumbs=Executors.newSingleThreadExecutor();
    private final LruCache<String,Bitmap> images=new LruCache<>(32);
    private final Set<String> selected=new LinkedHashSet<>();
    private final SimpleDateFormat stamp=new SimpleDateFormat("yyyy/MM/dd  HH:mm:ss",Locale.US);
    private final TextView[] tabs=new TextView[TABS.length];
    private final Rows rows=new Rows();
    private List<Group> visible=Collections.emptyList();
    private HistoryLibrary data;
    private ListView list;
    private TextView totals,notice,sort,all,manage,empty,quick;
    private TextView notifyToggle, detailState;
    private String detailId;
    private boolean fusionRefresh;
    private HistoryDialog quickDialog;
    private AlertDialog modal,basePicker;
    private int filter;
    private boolean bySize,working,refreshOnResume;
    private int dp(float n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private boolean live(){return !isFinishing()&&!isDestroyed();}
    private void toast(String s){if(live())Toast.makeText(this,s,Toast.LENGTH_SHORT).show();}
    private LinearLayout line(boolean column){
        LinearLayout v=new LinearLayout(this);v.setOrientation(column?LinearLayout.VERTICAL:LinearLayout.HORIZONTAL);
        v.setGravity(Gravity.CENTER_VERTICAL);return v;
    }
    private GradientDrawable shape(int color,int radius){
        GradientDrawable b=new GradientDrawable();b.setColor(color);b.setCornerRadius(dp(radius));return b;
    }
    private void put(LinearLayout parent,View v,int w,int h,float weight){
        parent.addView(v,new LinearLayout.LayoutParams(w,h,weight));
    }
    private TextView text(String s,int sp,int color,boolean bold){
        TextView t=new TextView(this);t.setText(s);t.setTextSize(sp);t.setTextColor(color);
        t.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
        if(bold)t.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        return t;
    }
    private TextView button(String s,View.OnClickListener click){
        TextView v=text(s,14,AMBER,true);v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(46));v.setMinWidth(dp(52));v.setPadding(dp(10),0,dp(10),0);
        v.setOnClickListener(click);return v;
    }
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        filter=Math.max(0,Math.min(TABS.length-1,getIntent().getIntExtra("filter",0)));
        quickDialog=new HistoryDialog(this,this::reload);
        LinearLayout root=line(true);root.setBackgroundColor(BG);SafeArea.bind(this,root);
        LinearLayout top=line(false);put(root,top,M,W,0);
        put(top,button("返回",v->finish()),W,W,0);
        TextView title=text("拍摄历史",18,WHITE,true);title.setGravity(Gravity.CENTER);put(top,title,0,W,1);
        quick=button("一键清理",v->{
            if(RawHistory.busy()){toast("请等待文件写入完成");return;}
            quickDialog.open();
        });
        put(top,quick,W,W,0);
        LinearLayout tools=line(true);
        tools.setGravity(Gravity.TOP);
        LinearLayout summary=line(false);summary.setPadding(dp(12),dp(4),0,dp(2));put(tools,summary,M,W,0);
        totals=text("",19,WHITE,true);put(summary,totals,0,W,1);
        sort=button("最新在前 ▾",v->{bySize=!bySize;render();});put(summary,sort,W,W,0);
        HorizontalScrollView bar=new HorizontalScrollView(this);bar.setHorizontalScrollBarEnabled(false);
        LinearLayout filters=line(false);bar.addView(filters);put(tools,bar,M,dp(48),0);
        for(int i=0;i<TABS.length;i++){
            final int f=i;
            TextView t=tabs[i]=button(TABS[i],v->{
                if(filter!=f){filter=f;selected.clear();render();}
            });
            LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(W,dp(38));p.setMargins(dp(3),0,dp(3),0);
            filters.addView(t,p);
        }
        notice=text("",12,SOFT,false);notice.setPadding(dp(12),dp(6),dp(12),dp(6));put(tools,notice,M,W,0);
        notifyToggle=button("开启后台融合通知",v->requestNotices());
        notifyToggle.setVisibility(View.GONE);
        put(tools,notifyToggle,M,W,0);
        FrameLayout stage=new FrameLayout(this);
        put(root,new AdaptivePane(stage,tools,true),M,0,1);
        empty=text("",15,SOFT,false);empty.setGravity(Gravity.CENTER);
        list=new ListView(this);list.setDividerHeight(0);list.setAdapter(rows);
        stage.addView(list,M,M);stage.addView(empty,M,M);list.setEmptyView(empty);
        LinearLayout foot=line(false);foot.setPadding(dp(2),dp(10),dp(6),dp(10));put(root,foot,M,W,0);
        all=button("全选",v->{
            if(selected.size()==visible.size())selected.clear();else for(Group g:visible)selected.add(g.id);
            selection();rows.notifyDataSetChanged();
        });
        put(foot,all,W,W,0);
        put(foot,button("刷新",v->{if(!working)reload();}),W,W,0);
        manage=button("",v->choose(new LinkedHashSet<>(selected)));put(foot,manage,0,W,1);
        setContentView(root);reload();
    }
    @Override protected void onResume(){
        super.onResume();
        FusionService.listen(fusionListener);
        showQueue();
        if(refreshOnResume&&!working){refreshOnResume=false;reload();}
    }
    @Override protected void onPause(){
        if(!FusionService.summary().isEmpty())refreshOnResume=true;
        FusionService.detach(fusionListener);
        super.onPause();
    }
    private final FusionService.Listener fusionListener=(id,result)->{
        if(!live())return;
        showQueue();
        if(id.equals(detailId)&&detailState!=null){
            detailState.setText(result.isEmpty()?FusionService.status(id):result);
            detailState.setVisibility(View.VISIBLE);
        }
        if(!result.isEmpty()){
            fusionRefresh=true;
            refreshIfIdle();
        }
    };
    private void refreshIfIdle(){
        if(!fusionRefresh||working||!selected.isEmpty()||modal!=null&&modal.isShowing())return;
        reload();
    }
    private void requestNotices(){
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED
                &&(!getPreferences(0).getBoolean("askedNotices",false)
                ||shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))){
            getPreferences(0).edit().putBoolean("askedNotices",true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},13);
            return;
        }
        try{
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE,getPackageName()));
        }catch(ActivityNotFoundException e){toast("请在系统设置中开启通知");}
    }
    @Override public void onRequestPermissionsResult(int code,String[] names,int[] results){
        super.onRequestPermissionsResult(code,names,results);
        if(code==13){
            showQueue();
            if(results.length==0||results[0]!=PackageManager.PERMISSION_GRANTED)
                toast("未开启通知，仍可在历史中查看进度");
        }
    }
    private void showQueue(){
        String queue=FusionService.summary();
        String hint=filter==COPIES||filter==RECORDS?"按整组统计，清理时可单选文件类型。":"轻点查看详情，勾选右侧方框进行批量管理。";
        notice.setText((data!=null&&data.skipped>0?data.skipped+" 项无法核验，已排除。":"")+
                (queue.isEmpty()?hint:"后台融合 · "+queue));
        boolean disabled=!getSystemService(NotificationManager.class).areNotificationsEnabled();
        notifyToggle.setVisibility(disabled&&(filter==0||filter==PHOTOS)?View.VISIBLE:View.GONE);
    }
    @Override protected void onDestroy(){
        quickDialog.close();if(modal!=null)modal.dismiss();if(basePicker!=null)basePicker.dismiss();
        io.shutdown();thumbs.shutdownNow();images.evictAll();super.onDestroy();
    }
    @Override boolean consumeBack(){
        if(selected.isEmpty())return false;
        selected.clear();selection();rows.notifyDataSetChanged();refreshIfIdle();
        return true;
    }
    private void reload(){
        if(!live()||working)return;
        fusionRefresh=false;working=true;data=null;selected.clear();images.evictAll();render();
        final Context app=getApplicationContext();
        io.execute(()->{
            try{
                Path root=Take.root(app).toPath();
                HistoryLibrary next=new HistoryLibrary(RawHistory.scan(root),ReportHistory.scan(root));
                PublishedHistory gallery=PublishedHistory.scan(app);
                next.skipped+=gallery.skipped;
                for(PublishedHistory.Item item:gallery.items)
                    next.addCopy(new Copy(item.group,item.kind,item.name,item.mime,item.uri.toString(),
                            item.bytes,()->item.remove(app)),item.when);
                runOnUiThread(()->{if(live()){working=false;data=next;render();refreshIfIdle();}});
            }catch(IOException|RuntimeException e){
                runOnUiThread(()->{if(live()){working=false;render();empty.setText("读取失败，请检查存储并刷新");}});
            }
        });
    }
    private void render(){
        visible=data==null?Collections.emptyList():data.list(filter,bySize);
        long bytes=0;for(Group g:visible)bytes+=g.bytes;
        totals.setText(working?"正在统计…":visible.size()+" 组  ·  "+size(bytes));
        sort.setText(bySize?"最大在前 ▾":"最新在前 ▾");
        quick.setText(filter==0?"一键清理":"全库清理");
        for(int i=0;i<tabs.length;i++){
            tabs[i].setTextColor(i==filter?BG:SOFT);tabs[i].setSelected(i==filter);
            tabs[i].setBackground(shape(i==filter?AMBER:0xff1c1d21,19));
        }
        showQueue();
        empty.setText(working?"正在核对本应用的原片、成片和记录…":"这里还没有素材");
        rows.notifyDataSetChanged();list.setSelection(0);selection();
    }
    private void selection(){
        boolean any=!selected.isEmpty();
        interceptBack(any);
        quick.setEnabled(!working&&!any);quick.setAlpha(quick.isEnabled()?1f:.4f);
        all.setEnabled(!visible.isEmpty());all.setText(any&&selected.size()==visible.size()?"取消全选":"全选");
        manage.setEnabled(any);manage.setBackground(shape(any?AMBER:0xff26272a,12));
        manage.setTextColor(any?BG:SOFT);manage.setText(any?"管理所选  ·  "+selected.size()+" 组":"未选择素材");
    }
    private final class Holder {
        final LinearLayout item=line(false);
        final FrameLayout picture=new FrameLayout(HistoryActivity.this);
        final ImageView image=new ImageView(HistoryActivity.this);
        final TextView fallback=text("",13,AMBER,true),name=text("",15,WHITE,true),
                when=text("",12,SOFT,false),info=text("",12,SOFT,false);
        final CheckBox check=new CheckBox(HistoryActivity.this);
        Future<?> pending;
        Group group;
        Holder(){
            item.setTag(this);item.setPadding(dp(8),dp(12),0,dp(12));
            picture.setBackground(shape(0xff26272c,9));picture.setClipToOutline(true);
            fallback.setGravity(Gravity.CENTER);image.setScaleType(ImageView.ScaleType.CENTER_CROP);
            picture.addView(fallback,M,M);picture.addView(image,M,M);put(item,picture,dp(60),dp(60),0);
            LinearLayout details=line(true);details.setPadding(dp(12),0,0,0);
            put(details,name,M,W,0);put(details,when,M,W,0);put(details,info,M,W,0);
            put(item,details,0,W,1);put(item,check,dp(48),dp(56),0);
            check.setOnClickListener(v->{
                if(check.isChecked())selected.add(group.id);else selected.remove(group.id);
                highlight();selection();
            });
            item.setOnClickListener(v->details(group));
            item.setOnLongClickListener(v->{check.performClick();return true;});
        }
        void highlight(){item.setBackgroundColor(check.isChecked()?0xff29251e:BG);}
        void bind(Group g){
            group=g;check.setChecked(selected.contains(g.id));highlight();
            name.setText(g.title());String time=stamp.format(new Date(g.time));
            when.setText(time+"  ·  "+size(g.bytes));info.setText(g.contents());
            check.setContentDescription("选择 "+time+" "+g.title());
            fallback.setText(g.badge());
            if(pending!=null)pending.cancel(false);
            image.setImageDrawable(null);
            for(Copy c:g.copies)if(c.kind!=DOWNLOAD){
                Bitmap cached=images.get(c.uri);
                if(cached!=null){image.setImageBitmap(cached);break;}
                pending=thumbs.submit(()->{
                    try{
                        Bitmap b=getContentResolver().loadThumbnail(Uri.parse(c.uri),new android.util.Size(192,192),null);
                        runOnUiThread(()->{
                            if(live()&&group==g&&b!=null){images.put(c.uri,b);image.setImageBitmap(b);}
                        });
                    }catch(IOException|RuntimeException ignored){}
                });
                break;
            }
        }
    }
    private final class Rows extends BaseAdapter{
        public int getCount(){return visible.size();}
        public Group getItem(int i){return visible.get(i);}
        public long getItemId(int i){return i;}
        public View getView(int i,View old,ViewGroup parent){
            Holder h=old==null?new Holder():(Holder)old.getTag();h.bind(getItem(i));return h.item;
        }
    }
    private void details(Group g){
        List<String> names=new ArrayList<>();List<Runnable> actions=new ArrayList<>();
        for(Copy c:g.copies){
            names.add((c.kind==LOG?"LUT 回放":label(c.kind))+" · "+size(c.bytes)+"\n"+c.name);
            actions.add(()->view(c));
        }
        if(g.linear!=null){
            names.add("另存合成 DNG 到下载目录");actions.add(()->LinearCopy.save(this,g.linear.toFile(),s->{toast(s);reload();}));
        }
        Path folder=g.originalFolder!=null?g.originalFolder:g.records.isEmpty()?null:g.records.get(0).file.getParent();
        if(folder!=null){
            names.add("复制素材目录");actions.add(()->{
                getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("原帧 RAW",folder.toString()));
                toast("目录已复制");
            });
        }
        for(ReportHistory.Item r:g.records){
            names.add("查看 "+r.file.getFileName()+"  ·  "+size(r.bytes));actions.add(()->preview(r));
        }
        StringBuilder detail=new StringBuilder(stamp.format(new Date(g.time))+"  ·  "+size(g.bytes));
        for(int k:KINDS)if(g.count(k)>0)detail.append("\n").append(label(k)).append("  ·  ")
            .append(g.count(k)).append("  ·  ").append(size(g.bytes(k)));
        ScrollView scroll=new ScrollView(this);LinearLayout body=line(true);scroll.addView(body);
        body.setPadding(dp(22),dp(8),dp(22),0);
        TextView info=text(detail.toString(),14,SOFT,false);info.setLineSpacing(dp(2),1f);put(body,info,M,W,0);
        TextView capture=text("",14,WHITE,false);put(body,capture,M,W,0);
        TextView state=text(FusionService.status(g.id),14,AMBER,true);
        state.setPadding(0,dp(8),0,0);
        state.setVisibility(state.length()==0?View.GONE:View.VISIBLE);
        put(body,state,M,W,0);
        TextView retry=button("",null);
        retry.setVisibility(View.GONE);
        put(body,retry,M,W,0);
        for(int i=0;i<names.size();i++){
            final Runnable action=actions.get(i);
            TextView b=button(names.get(i),v->{modal.dismiss();action.run();});
            b.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);b.setPadding(0,dp(8),0,dp(8));put(body,b,M,W,0);
        }
        modal=new AlertDialog.Builder(this).setTitle(g.title()).setView(scroll)
                .setNegativeButton("关闭",null).setPositiveButton("管理本组",(d,i)->choose(Collections.singleton(g.id))).show();
        AlertDialog opened=modal;
        detailId=g.id;
        detailState=state;
        opened.setOnDismissListener(d->{
            detailId=null;
            detailState=null;
            refreshIfIdle();
        });
        for(ReportHistory.Item r:g.records)if(r.file.getFileName().toString().matches("(shift|movie|take|capture)\\.json")){
            io.execute(()->readDetails(g,r,opened,capture,state,retry));
            break;
        }
    }
    private void readDetails(Group group, ReportHistory.Item record, AlertDialog opened,
                             TextView capture, TextView state, TextView retry) {
        String stats="", label="", action="";
        try{
            if(!record.unchanged())throw new IOException("记录已更新，请刷新");
            JSONObject report=FusionJob.readReport(record.file);
            stats=captureStats(record,report);
            if(group.matches(PHOTOS)){
                if(report.has("fusionElapsedMs")){
                    stats+=String.format(Locale.CHINA,"\n本次排队 %.1f 秒 · 后台处理 %.1f 秒",
                            report.optLong("fusionQueueMs")/1000.0,report.optLong("fusionElapsedMs")/1000.0);
                }
                label=FusionJob.stateLabel(report);
                action=FusionJob.retryAction(record.file.getParent(),report);
                if(group.count(MediaNames.JPEG)>0){
                    action=action.equals("补存 JPEG")?"核对已发布 JPEG":"";
                    if(!action.isEmpty())label="相册已有照片，可核对并恢复发布记录";
                }
                if("published".equals(report.optString("fusionState"))
                        &&(group.linear==null||group.count(MediaNames.JPEG)==0))
                    label="成片曾发布，部分文件已移走或当前不可见";
            }
        }catch(Exception e){
            if(e instanceof FileSystemException||e instanceof SecurityException)label="素材无法读取或已移走，请刷新";
            else if(e instanceof IOException)label=PortableCamera.why(e);
            else label="拍摄记录不完整";
        }
        String info=stats, status=label, title=action;
        runOnUiThread(()->{
            if(!live()||!opened.isShowing())return;
            if(!info.isEmpty()){capture.setPadding(0,dp(8),0,0);capture.setText(info);}
            if(!FusionService.active(group.id)&&state.length()==0&&!status.isEmpty()){
                state.setText(status);
                state.setVisibility(View.VISIBLE);
            }
            if(title.isEmpty()||FusionService.active(group.id))return;
            retry.setText(title);
            retry.setVisibility(View.VISIBLE);
            retry.setOnClickListener(v->{
                retry.setEnabled(false);
                io.execute(()->retryFusion(record,opened));
            });
        });
    }
    private void retryFusion(ReportHistory.Item record, AlertDialog opened){
        String outcome;
        try{
            if(!record.unchanged())throw new IOException("拍摄记录已更新，请刷新后重试");
            outcome=FusionService.submit(getApplicationContext(),record.group);
        }catch(IOException|RuntimeException e){outcome="原片或记录已变更，请刷新后重试";}
        String message=outcome;
        runOnUiThread(()->{
            if(!live())return;
            if(opened.isShowing())opened.dismiss();
            toast(message);
            showQueue();
        });
    }
    private static String captureStats(ReportHistory.Item r,JSONObject j){
        try{
            if(r.group.startsWith("PORT_")||r.group.startsWith("RFVIDEO_")){
                boolean movie=r.group.startsWith("RFVIDEO_");
                List<String> data=new ArrayList<>();
                String camera=j.optString("cameraId",""),format=j.optString(movie?"codec":"format","");
                if(!camera.isEmpty())data.add("相机 "+camera);
                if(!format.isEmpty())data.add(format);
                if(movie&&j.has("profile"))data.add(j.optString("profile"));
                int width=j.optInt("width"),height=j.optInt("height");
                if(width>0&&height>0)data.add(width+" × "+height);
                if(movie&&j.optInt("targetFps")>0)data.add("目标 "+j.optInt("targetFps")+" fps");
                if(movie&&j.optDouble("renderFps",0)>0)
                    data.add(String.format(Locale.US,"渲染 %.1f fps",j.optDouble("renderFps")));
                if(!movie&&"HDR3".equals(j.optString("mode")))
                    data.add(j.optBoolean("hdrComplete")?"HDR 已合成":"HDR 未完成");
                if(!movie&&j.optInt("shiftTarget")>0){
                    int n=j.optInt("shiftTarget");
                    data.add((n==48?"HDR 超分 ±"+j.optInt("bracketStops",1)+" EV":"超分")+" · "+n+" 张");
                    String engine=j.optString("shiftEngine","");
                    if(!engine.isEmpty())data.add("native-grid".equals(engine)?"C++ 局部融合":"Java 兼容融合");
                    if(j.has("shiftAccepted"))data.add("配准 "+j.optInt("shiftAccepted")+" / "+n);
                    if(j.has("shiftSupportPercent"))data.add(String.format(Locale.CHINA,
                        "多帧覆盖 %.1f%%",j.optDouble("shiftSupportPercent")));
                    if(j.has("shiftFallback"))data.add("回退原因 "+j.optString("shiftFallback"));
                    if(j.optBoolean("legacyDngCalibration"))data.add("旧组 · DNG 色彩近似重建");
                    if(j.optInt("jpegWidth")>0)data.add("JPEG "+j.optInt("jpegWidth")+" × "+j.optInt("jpegHeight"));
                    else if(j.has("shiftPreviewError"))data.add("JPEG 未保存");
                    if(j.optBoolean("shiftComplete"))
                        data.add("合成 "+j.optInt("outputWidth")+" × "+j.optInt("outputHeight"));
                    else data.add("未合成");
                    if(j.has("shiftReference"))data.add("基准为第 "+(j.optInt("shiftReference")+1)+" 张");
                    org.json.JSONObject skipped=j.optJSONObject("shiftRejected");
                    if(skipped!=null){
                        int exposure=skipped.optInt("exposure"),texture=skipped.optInt("texture");
                        int motion=skipped.optInt("consensus");
                        if(skipped.optInt("search")>0)data.add("粗搜无候选 "+skipped.optInt("search")+" 张");
                        if(skipped.optInt("ambiguous")>0)data.add("匹配冲突 "+skipped.optInt("ambiguous")+" 张");
                        if(skipped.optInt("outlier")>0)data.add("孤立偏移 "+skipped.optInt("outlier")+" 张");
                        if(skipped.optInt("local")>0)data.add("局部支持不足 "+skipped.optInt("local")+" 张");
                        if(exposure>0)data.add("曝光异常 "+exposure+" 张");
                        if(texture>0)data.add("细节不足 "+texture+" 张");
                        if(motion>0)data.add("位移证据不足 "+motion+" 张");
                    }
                    if(j.optInt("focusSamples")>1){
                        double low=j.optDouble("focusMinDiopters"),high=j.optDouble("focusMaxDiopters");
                        data.add(String.format(Locale.US,"对焦屈光度 %.3f–%.3f D",low,high));
                    }
                    if(j.optInt("lensMovingFrames")>0)data.add("镜头移动 "+j.optInt("lensMovingFrames")+" 张");
                }
                if(!movie&&j.optInt("saved")>0)data.add("实拍 "+j.optInt("saved")+" 张");
                if(!movie&&j.optLong("captureElapsedMs")>0)
                    data.add("原片采集 "+CaptureBudget.seconds(j.optLong("captureElapsedMs")/1000.0));
                if(!movie&&j.optDouble("captureFps",0)>0){
                    data.add(String.format(Locale.US,"实测 %.1f fps · 平均 %.1f ms · 最长 %.1f ms",
                        j.optDouble("captureFps"),j.optDouble("meanIntervalMs"),j.optDouble("maxIntervalMs")));
                    String speed=j.optString("burstSpeed");
                    String label="fast".equals(speed)?"高速 · ":"serial".equals(speed)?"兼容 · ":
                            "auto".equals(speed)?"自动 · ":"";
                    if(j.has("burstDepth"))
                        data.add(label+(j.optInt("burstDepth")>1?"队列 "+j.optInt("burstDepth"):"单发"));
                }
                String issue=j.optString("issue","");
                return String.join(" · ",data)+(issue.isEmpty()?"":"\n"+issue);
            }
            if(r.group.startsWith("SHIFT_")){
                String text="实拍 "+j.getInt("saved")+" 张";
                if(j.optBoolean("hdrRequested"))text+=" · ±"+j.optInt("bracketStops",1)+" EV";
                if(j.has("registeredIncludingRef"))text+=" · 配准 "+j.getInt("registeredIncludingRef")+" 张";
                if(j.has("supportPercent"))text+=String.format(Locale.CHINA,"\n多帧覆盖 %.1f%%",j.getDouble("supportPercent"));
                if(j.has("measuredBaseMeanNs"))text+=String.format(Locale.CHINA," · 基准 %.2f ms",j.getDouble("measuredBaseMeanNs")/1e6);
                return text;
            }
            int frames=j.optInt("count",j.optInt("frames",-1));
            double fps=j.optDouble("fps",j.optDouble("sensorFps",0));
            return frames<0?"":frames+" 帧"+(fps>0?String.format(Locale.CHINA," · %.2f fps",fps):"");
        }catch(Exception ignored){return "";}
    }
    private void view(Copy c){
        Intent intent=c.kind==LOG?new Intent(this,PlaybackActivity.class).setData(Uri.parse(c.uri))
            .putExtra("name",c.name).putExtra("look",getIntent().getIntExtra("look",LookCatalog.STANDARD_709)):
            new Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(c.uri),c.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try{startActivity(intent);refreshOnResume=true;}
        catch(RuntimeException ex){toast("未找到可打开此文件的应用");}
    }
    private void preview(ReportHistory.Item r){
        AlertDialog box=modal=new AlertDialog.Builder(this).setTitle(r.file.getFileName().toString())
                .setMessage("正在读取…").setPositiveButton("关闭",null).show();
        io.execute(()->{
            String message;
            try{
                if(!r.unchanged())throw new IOException();
                byte[] bytes=new byte[16384];int count=0;
                try(InputStream in=Files.newInputStream(r.file,LinkOption.NOFOLLOW_LINKS)){
                    int n;while(count<bytes.length&&(n=in.read(bytes,count,bytes.length-count))>0)count+=n;
                }
                message=(r.bytes>count?"仅预览前 16 KiB\n\n":"")+new String(bytes,0,count,StandardCharsets.UTF_8);
            }catch(IOException|RuntimeException e){message="记录已变动或不可用，请刷新";}
            final String body=message;
            runOnUiThread(()->{if(live()&&box.isShowing())box.setMessage(body);});
        });
    }
    private void choose(Set<String> ids){
        if(working||data==null||ids.isEmpty())return;
        if(RawHistory.busy()){toast("请等待文件写入完成");return;}
        new Choice(ids).show();
    }
    // A fresh choice every time. Selecting groups alone never marks a public file.
    private final class Choice {
        final Set<String> ids;
        final Set<String> uris=new HashSet<>();
        final List<Copy> copies=new ArrayList<>();
        final TextView summary=text("",16,AMBER,true);
        final HistoryLibrary source=data;
        int mask;
        AlertDialog picker,extra;
        TextView publicButton;
        Choice(Set<String> ids){
            this.ids=ids;
            for(String id:ids)copies.addAll(source.groups.get(id).copies);
        }
        void update(){
            Selection s=source.select(ids,mask,uris);
            summary.setText(s.count==0?"尚未勾选文件":s.ids.size()+" 组 · "+s.count+" 个文件 · "+size(s.bytes));
            if(publicButton!=null)publicButton.setText("相册与下载  ·  已选 "+uris.size()+" / "+copies.size()+"   ›");
            picker.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(s.count>0);
        }
        void show(){
            ScrollView scroll=new ScrollView(HistoryActivity.this);
            LinearLayout body=line(true);body.setPadding(dp(18),dp(10),dp(18),dp(6));scroll.addView(body);
            put(body,summary,M,W,0);
            Selection options=source.select(ids,PRIVATE,Collections.emptySet());
            for(int k:KINDS)if(options.count(k)>0){
                CheckBox box=new CheckBox(HistoryActivity.this);
                box.setMinHeight(dp(52));box.setPadding(dp(6),dp(6),0,dp(6));box.setTextSize(15);
                box.setText(label(k)+"\n"+options.count(k)+" 个文件 · "+size(options.bytes(k)));
                box.setOnCheckedChangeListener((v,checked)->{mask=checked?mask|k:mask&~k;update();});
                put(body,box,M,W,0);
            }
            if(!copies.isEmpty()){
                publicButton=button("",v->publicFiles());publicButton.setBackground(shape(0xff343331,10));
                put(body,publicButton,M,W,0);
                TextView note=text("相册和下载副本默认保留，需要单独选择。",13,SOFT,false);
                note.setPadding(0,dp(8),0,0);put(body,note,M,W,0);
            }
            picker=basePicker=modal=new AlertDialog.Builder(HistoryActivity.this).setTitle("管理 "+ids.size()+" 组素材").setView(scroll)
                .setPositiveButton("核对清单",null).setNegativeButton("取消",null).show();
            picker.setOnDismissListener(d->{if(basePicker==d)basePicker=null;});
            picker.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->confirm());
            update();
        }
        void publicFiles(){
            String[] labels=new String[copies.size()];boolean[] checked=new boolean[labels.length];
            for(int i=0;i<labels.length;i++){
                Copy c=copies.get(i);checked[i]=uris.contains(c.uri);
                labels[i]=label(c.kind)+" · "+size(c.bytes)+"\n"+c.name;
            }
            extra=new AlertDialog.Builder(HistoryActivity.this).setTitle("单独选择相册与下载文件")
                .setMultiChoiceItems(labels,checked,(d,i,on)->checked[i]=on)
                .setNegativeButton("取消",null).setPositiveButton("应用选择",(d,i)->{
                    uris.clear();
                    for(int n=0;n<checked.length;n++)if(checked[n])uris.add(copies.get(n).uri);
                    update();
                }).create();
            openExtra();
        }
        void openExtra(){
            extra.setOnDismissListener(d->{if(modal==d)modal=picker;});
            modal=extra;extra.show();
        }
        void confirm(){
            Selection s=source.select(ids,mask,uris);
            if(s.count==0||source!=data)return;
            StringBuilder msg=new StringBuilder(s.ids.size()+" 组 · 预计释放 "+size(s.bytes)+"\n");
            if(s.ids.size()==1)msg.append(s.ids.iterator().next()).append("\n");
            for(int k:KINDS)if(s.count(k)>0)
                msg.append("\n").append(label(k)).append(" · ").append(s.count(k)).append(" 个");
            if((s.kinds&RawHistory.UNFINISHED)!=0)msg.append("\n未合成的原片可能是唯一副本。");
            if((s.kinds&RawHistory.PORTABLE)!=0)msg.append("\n通用 RAW 原片可能是照片的唯一副本。");
            if((s.kinds&REPORT)!=0)for(String id:s.ids){
                Group g=source.groups.get(id);
                if(g.count(REPORT)>0&&g.count(RawHistory.PORTABLE)>g.portableDng){
                    msg.append("\n所选记录含 .raw 文件的解码参数，删除前请连同原片备份。");
                    break;
                }
            }
            if((s.kinds&RawHistory.CINEMA)!=0)msg.append("\n所选 CinemaDNG 录像的逐帧原片将被删除。");
            if((s.kinds&RawHistory.SOURCES)!=0)msg.append("\n删除原片后无法再用它们重新合成。");
            if(!s.copies.isEmpty()){
                msg.append("\n\n同时删除以下相册或下载文件");
                for(Copy c:s.copies)msg.append("\n").append(c.name);
            }else msg.append("\n\n相册和下载文件全部保留。");
            msg.append("\n\n永久删除，不进入回收站。");
            extra=new AlertDialog.Builder(HistoryActivity.this).setTitle("永久删除 "+s.count+" 个文件？")
                .setMessage(msg).setNegativeButton("返回",null)
                .setPositiveButton(s.copies.isEmpty()?"永久删除":"确认含公开文件",(d,i)->{
                    if(!live()||source!=data||working)return;
                    picker.dismiss();erase(s);
                }).create();
            openExtra();
            extra.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xffff7878);
        }
    }
    private void erase(Selection s){
        working=true;
        final HistoryLibrary source=data;
        AlertDialog progress=modal=new AlertDialog.Builder(this).setMessage("正在逐项核验并清理…").setCancelable(false).show();
        io.execute(()->{
            String status;
            try{
                RawHistory.Result r=source.clean(s);
                status="已删除 "+r.deleted+" 个文件，合计 "+size(r.bytes)+"。"+
                    (r.skipped==0?"":"\n"+r.skipped+" 个文件已变化或无法删除，已跳过。");
                reconcile(s);
            }catch(IOException|RuntimeException e){status="清理未完成，已重新扫描。请检查存储并核对剩余文件。";}
            final String msg=status;
            runOnUiThread(()->{
                if(!live())return;
                progress.dismiss();working=false;reload();
                modal=new AlertDialog.Builder(this).setTitle("清理结果").setMessage(msg).setPositiveButton("完成",null).show();
            });
        });
    }
    private void reconcile(Selection s){
        SharedPreferences raw=getSharedPreferences("raw",MODE_PRIVATE);
        String folder=raw.getString("shiftFolder",""),jpeg=raw.getString("shiftPhoto","");
        SharedPreferences.Editor looks=getSharedPreferences("movieLooks",MODE_PRIVATE).edit();
        for(Copy copy:s.copies)if(copy.kind==LOG&&s.removed.contains(copy.uri))
            looks.remove(copy.name).remove("ev10:"+copy.name);
        looks.apply();
        if(!folder.isEmpty()&&s.ids.contains(new File(folder).getName())){
            SharedPreferences.Editor e=raw.edit();
            if(s.removed.contains(jpeg))e.remove("shiftPhoto");
            if((s.kinds&REPORT)!=0&&!new File(folder,"shift.json").isFile())
                e.remove("shiftSummary").remove("shiftDng").remove("shiftPhoto").remove("shiftFolder");
            e.apply();
        }
    }
}
