package lab.x200s.raw;

import android.app.*;
import android.graphics.Typeface;
import android.view.Gravity;
import android.widget.*;
import java.io.IOException;
import java.util.Locale;
import static lab.x200s.raw.RawHistory.*;

/** Opened only by a user gesture. Selection is never saved for the next visit. */
final class HistoryDialog {
    private static final int[] KINDS={SOURCES,UNFINISHED,LINEAR,CINEMA,PORTABLE};
    private static final String[] NAMES={"已合成的连拍原片","未完成或无合成 DNG 的连拍","合成 Linear DNG","CinemaDNG 录像序列","通用 RAW 原片（DNG / RAW）"};
    private final Activity host;
    private final Runnable refresh;
    private AlertDialog dialog,confirm;
    private Thread scan;
    private int mask;

    HistoryDialog(Activity host){this(host,()->{});}
    HistoryDialog(Activity host,Runnable refresh){this.host=host;this.refresh=refresh;}
    private int dp(int n){return Math.round(n*host.getResources().getDisplayMetrics().density);}
    private static String size(long n){
        if(n==0)return "0 B";
        if(n<(1<<20))return String.format(Locale.US,"%.1f KiB",n/1024.);
        if(n<(1L<<30))return String.format(Locale.US,"%.1f MiB",n/1048576.);
        return String.format(Locale.US,"%.2f GiB",n/1073741824.);
    }
    private boolean showing(){
        return !host.isFinishing()&&!host.isDestroyed()&&dialog!=null&&dialog.isShowing();
    }
    void close(){
        if(scan!=null)scan.interrupt();
        if(confirm!=null)confirm.dismiss();
        if(dialog!=null)dialog.dismiss();
    }
    private AlertDialog waiting(String message){
        LinearLayout line=new LinearLayout(host);
        line.setPadding(dp(24),dp(24),dp(24),dp(24));
        line.setGravity(Gravity.CENTER_VERTICAL);
        line.addView(new ProgressBar(host),dp(28),dp(28));
        TextView label=new TextView(host);
        label.setPadding(dp(16),0,0,0);label.setTextSize(15);label.setText(message);
        line.addView(label);
        return new AlertDialog.Builder(host).setView(line).setCancelable(false).create();
    }
    void open(){
        if(showing())return;
        final AlertDialog progress=dialog=waiting("正在统计历史素材…");
        final Thread task=new Thread(()->{
            try{
                Plan plan=RawHistory.scan(Take.root(host.getApplicationContext()).toPath());
                host.runOnUiThread(()->{
                    if(dialog!=progress||!showing())return;
                    scan=null;choose(plan);
                });
            }catch(IOException|RuntimeException e){
                host.runOnUiThread(()->{
                    if(dialog==progress&&showing())result("无法统计素材","请检查存储是否可用。没有删除文件。");
                });
            }
        },"RawFrame history scan");
        scan=task;
        progress.setCancelable(true);
        progress.setOnCancelListener(d->task.interrupt());
        progress.show();task.start();
    }
    private TextView line(int sp,int color,String text){
        TextView label=new TextView(host);
        label.setTextSize(sp);label.setTextColor(color);label.setText(text);
        label.setPadding(0,dp(6),0,dp(6));
        return label;
    }
    private void choose(Plan plan){
        String skipped=plan.unverified==0?"":"\n有 "+plan.unverified+" 项无法校验，已排除。";
        if(plan.count(RAW_KINDS)==0){
            result("一键清理","没有可清理的原帧素材。"+skipped);return;
        }
        dialog.dismiss();
        ScrollView scroll=new ScrollView(host);
        LinearLayout body=new LinearLayout(host);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22),dp(6),dp(18),dp(4));
        scroll.addView(body);
        TextView total=line(20,MainActivity.AMBER,"");
        total.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));
        body.addView(total);
        body.addView(line(13,MainActivity.SOFT,"每项包含全部历史组，也包括最近一组。相册 JPEG、MP4、下载副本和拍摄记录会保留。"+skipped));
        mask=plan.count(SOURCES)>0?SOURCES:0;
        for(int i=0;i<KINDS.length;i++){
            int kind=KINDS[i],n=plan.count(kind);
            if(n==0&&kind==PORTABLE)continue;
            CheckBox box=new CheckBox(host);
            box.setText(NAMES[i]+"\n"+(n==0?"无可清理文件":plan.groups(kind)+" 组  ·  "+n+" 个文件  ·  "+size(plan.bytes(kind))));
            box.setTextSize(15);box.setMinHeight(dp(60));box.setEnabled(n!=0);
            box.setPadding(dp(8),dp(6),0,dp(6));
            box.setChecked((mask&kind)!=0);
            box.setOnCheckedChangeListener((v,checked)->{
                mask=checked?mask|kind:mask&~kind;
                selection(plan,total);
            });
            body.addView(box,MainActivity.M,MainActivity.W);
        }
        body.addView(line(13,MainActivity.SOFT,"未完成项包含可识别的临时帧、旧版和已移走合成 DNG 的原片。删除连拍原片后，无法再用这组原片重新合成。"));
        dialog=new AlertDialog.Builder(host).setTitle("一键清理").setView(scroll)
            .setNegativeButton("取消",null).setPositiveButton("清理所选",null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->ask(plan,mask));
        selection(plan,total);
    }
    private void selection(Plan plan,TextView label){
        label.setText(mask==0?"请选择要清理的素材":"预计释放 "+size(plan.bytes(mask)));
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setEnabled(mask!=0);
    }
    private void ask(Plan plan,int selected){
        if(selected==0||confirm!=null&&confirm.isShowing())return;
        StringBuilder msg=new StringBuilder();
        for(int i=0;i<KINDS.length;i++)if((selected&KINDS[i])!=0)
            msg.append(NAMES[i]).append("  ·  ").append(plan.count(KINDS[i])).append(" 个文件\n");
        msg.append("\n共 ").append(plan.groups(selected)).append(" 组，预计释放 ").append(size(plan.bytes(selected))).append("。");
        if((selected&UNFINISHED)!=0)msg.append("\n未合成的原片可能是唯一副本。");
        if((selected&PORTABLE)!=0)msg.append("\n通用 RAW 原片可能是照片的唯一副本。");
        if((selected&LINEAR)!=0)msg.append("\n将删除应用内的合成 DNG，可能失去最后一份 DNG。");
        if((selected&CINEMA)!=0)msg.append("\n将删除所列 CinemaDNG 录像的全部可识别帧。");
        msg.append("\n\n文件不进回收站，删除后无法撤销。");
        confirm=new AlertDialog.Builder(host).setTitle("永久删除 "+plan.count(selected)+" 个文件？")
            .setMessage(msg).setNegativeButton("返回",null)
            .setPositiveButton("永久删除",(d,i)->remove(plan,selected)).show();
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xffff767b);
    }
    private void remove(Plan plan,int selected){
        dialog.dismiss();
        dialog=waiting("正在逐项核对并清理…");dialog.show();
        new Thread(()->{
            try{
                Result r=plan.clean(selected);
                String msg="已永久删除 "+r.deleted+" 个文件，合计 "+size(r.bytes)+"。"+
                    (r.skipped==0?"":"\n"+r.skipped+" 个文件已变动或无法删除，已跳过。");
                host.runOnUiThread(()->{result(r.skipped==0?"清理完成":"部分文件未清理",msg);refresh.run();});
            }catch(IOException|RuntimeException e){
                host.runOnUiThread(()->{result("清理未完成","请等待拍摄和保存结束，再重新扫描核对剩余文件。");refresh.run();});
            }
        },"RawFrame history cleanup").start();
    }
    private void result(String title,String message){
        if(!showing())return;
        dialog.dismiss();
        dialog=new AlertDialog.Builder(host).setTitle(title).setMessage(message)
            .setPositiveButton("完成",null).show();
    }
}
