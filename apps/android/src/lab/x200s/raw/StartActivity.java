package lab.x200s.raw;

import android.Manifest;
import android.app.Activity;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.*;
import android.widget.*;

/** Route before constructing the native 4K pipeline or any of its views. */
public final class StartActivity extends Activity {
    private TextView message;
    private Button retry;
    private boolean asked,scanning,resumed;
    private DeviceCatalog catalog;
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        ScrollView page=new ScrollView(this);
        page.setFillViewport(true);
        page.setBackgroundColor(0xff090a0c);SafeArea.bind(this,page);
        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);root.setGravity(Gravity.CENTER);
        page.addView(root,ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.WRAP_CONTENT);
        TextView title=new TextView(this);title.setText("原帧 RAW");title.setTextSize(25);
        title.setTextColor(0xffffce69);root.addView(title);
        message=new TextView(this);message.setTextSize(15);message.setGravity(Gravity.CENTER);
        int margin=Math.round(20*getResources().getDisplayMetrics().density);
        message.setMaxWidth(26*margin);message.setPadding(margin,margin,margin,margin);
        message.setText("正在匹配镜头、RAW 和录像编码器…");root.addView(message);
        retry=new Button(this);retry.setVisibility(View.GONE);root.addView(retry);
        Button history=new Button(this);history.setText("拍摄历史");root.addView(history);
        history.setOnClickListener(v->startActivity(new Intent(this,HistoryActivity.class)));
        setContentView(page);
    }
    @Override protected void onResume(){super.onResume();resumed=true;check();}
    @Override protected void onPause(){resumed=false;super.onPause();}
    private void check(){
        if(!resumed||scanning||isFinishing()||isDestroyed())return;
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){
            message.setText("允许相机权限后，原帧会检测可用镜头和拍摄格式。检测不会保存照片或录像。");
            retry.setVisibility(View.VISIBLE);retry.setText("允许使用相机");
            retry.setOnClickListener(v->{
                if(shouldShowRequestPermissionRationale(Manifest.permission.CAMERA))ask();
                else startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:"+getPackageName())));
            });
            if(!asked)ask();
            return;
        }
        if(catalog!=null){
            if(catalog.lenses.isEmpty()){
                message.setText("没有可拍摄的 Camera2 镜头，请检查相机权限与隐私开关。");
                retry.setText("查看设备检测");
                retry.setVisibility(View.VISIBLE);
                retry.setOnClickListener(v->DeviceCatalog.show(this,"没有可拍摄的镜头"));
                return;
            }
            boolean portable=!catalog.pro||getSharedPreferences(DeviceCatalog.PREF,0).getBoolean("portable",false);
            startActivity(new Intent(this,portable?PortableActivity.class:MainActivity.class));finish();return;
        }
        retry.setVisibility(View.GONE);message.setText("正在匹配镜头、RAW 和录像编码器…");
        scanning=true;
        new Thread(()->{
            try{
                DeviceCatalog found=DeviceCatalog.load(getApplicationContext(),getIntent().getBooleanExtra("rescan",false));
                runOnUiThread(()->{scanning=false;catalog=found;check();});
            }catch(Exception|LinkageError e){
                runOnUiThread(()->{
                    scanning=false;if(isDestroyed()||isFinishing())return;
                    message.setText("检测失败 · "+e.getMessage());retry.setText("重新检测");
                    retry.setOnClickListener(v->check());retry.setVisibility(View.VISIBLE);
                });
            }
        },"RawFrame device probe").start();
    }
    private void ask(){asked=true;requestPermissions(new String[]{Manifest.permission.CAMERA},20);}
    @Override public void onRequestPermissionsResult(int what,String[] p,int[] grants){
        super.onRequestPermissionsResult(what,p,grants);
        if(what==20)check();
    }
}
