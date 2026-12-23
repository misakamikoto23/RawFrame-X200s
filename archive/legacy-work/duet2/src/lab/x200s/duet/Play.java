package lab.x200s.duet;

import android.app.Activity;
import android.os.Bundle;
import android.view.*;
import android.widget.*;
import java.io.File;

public final class Play extends Activity {
    @Override protected void onCreate(Bundle state){
        super.onCreate(state);
        String take=getIntent().getStringExtra("take");
        if(take==null||!take.matches("Take_[0-9]{8}_[0-9]{6}_[0-9]{3}")){finish();return;}
        try{
            File mp4=new File(new File(Recorder.root(this),take),"fusion.mp4");
            if(!mp4.isFile()){finish();return;}
            FrameLayout root=new FrameLayout(this);
            VideoView film=new VideoView(this);
            root.addView(film,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));
            setContentView(root);
            Button back=new Button(this);back.setText("返回拍摄");
            root.addView(back,new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.LEFT));
            back.setOnClickListener(v->finish());
            film.setMediaController(new MediaController(this));
            film.setVideoPath(mp4.getAbsolutePath());film.start();
        }catch(Exception e){finish();}
    }
}
