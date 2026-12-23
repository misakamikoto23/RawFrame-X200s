package lab.x200s.raw;

import android.app.Activity;
import android.content.pm.ActivityInfo;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.TextView;
import java.io.File;
import org.json.*;

/** Visible layout-only self check. No MediaStore queries, codec or camera. */
final class LayoutCheck implements Runnable {
    private final Activity owner;
    private final View root,header,save,panel;
    private final JSONArray checks=new JSONArray();
    private int index,tries;
    private static final int[] SIZES={ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE};
    private LayoutCheck(Activity a,View root,View header,View save,View panel){
        owner=a;this.root=root;this.header=header;this.save=save;this.panel=panel;
    }
    static void begin(Activity a,View root,View header,View save,View panel,View stage,TextView status){
        stage.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            new int[]{0xff002623,0xff786d69,0xffc09266,0xfff9dfb9}));
        status.setShadowLayer(5,0,2,Color.BLACK);
        status.setText("原帧  ·  合成界面检查\n正在核对系统栏边界");
        stage.setClickable(false);
        a.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LayoutCheck test=new LayoutCheck(a,root,header,save,panel);
        test.next();
    }
    private void next(){
        tries=0;owner.setRequestedOrientation(SIZES[index]);root.postDelayed(this,900);
    }
    private static Rect screenRect(View v){
        int[] xy=new int[2];v.getLocationOnScreen(xy);
        return new Rect(xy[0],xy[1],xy[0]+v.getWidth(),xy[1]+v.getHeight());
    }
    @Override public void run(){
        if(owner.isFinishing()||owner.isDestroyed())return;
        try{
            Rect window=owner.getWindowManager().getCurrentWindowMetrics().getBounds();
            WindowInsets in=root.getRootWindowInsets();
            if((in==null||(window.width()>window.height())!=(index>0)||root.isLayoutRequested()||
                    !owner.hasWindowFocus())&&tries++<15){root.postDelayed(this,120);return;}
            if(in==null)throw new IllegalStateException("No system insets");
            Insets bars=SafeArea.bounds(in);
            Rect safe=new Rect(window.left+bars.left,window.top+bars.top,
                    window.right-bars.right,window.bottom-bars.bottom);
            Rect a=screenRect(header),b=screenRect(save),c=screenRect(panel);
            boolean ok=safe.contains(a)&&safe.contains(b)&&safe.contains(c)&&a.top>safe.top&&c.bottom<safe.bottom&&a.bottom<c.top;
            checks.put(new JSONObject().put("screen",window.flattenToString()).put("safe",safe.flattenToString())
                .put("rotation",owner.getDisplay().getRotation()).put("header",a.flattenToString())
                .put("export",b.flattenToString()).put("panel",c.flattenToString())
                .put("topPx",a.top-safe.top).put("bottomPx",safe.bottom-c.bottom).put("clear",ok));
            File dir=new File(Take.root(owner).getParentFile(),"ExportReports");
            if(!dir.isDirectory())dir.mkdirs();
            MovieTake.json(dir,"Layout-15.json",new JSONObject().put("checks",checks).put("done",index==2));
            if(++index<SIZES.length){next();return;}
        }catch(Exception ex){android.util.Log.w("RawFrame","Layout check failed",ex);}
        owner.finishAndRemoveTask();
    }
}
