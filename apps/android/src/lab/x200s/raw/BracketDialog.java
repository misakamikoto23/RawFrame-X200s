package lab.x200s.raw;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import java.util.function.IntConsumer;

/** The bracket is a stills preference shared by both camera screens. */
final class BracketDialog {
    private static SharedPreferences prefs(Activity a){
        return a.getSharedPreferences("stillBracket",0);
    }
    static int read(Activity a){
        return Math.max(1,Math.min(3,prefs(a).getInt("stops",1)));
    }
    static void save(Activity a,int stops){
        prefs(a).edit().putInt("stops",stops).apply();
    }
    static void choose(Activity a,IntConsumer selected){
        String[] labels={"±1 EV    ·    ½× / 1× / 2× 快门时间",
                         "±2 EV    ·    ¼× / 1× / 4× 快门时间",
                         "±3 EV    ·    ⅛× / 1× / 8× 快门时间"};
        new AlertDialog.Builder(a).setTitle("48 张 HDR 超分 · 每档 16 张")
            .setSingleChoiceItems(labels,read(a)-1,(d,i)->{
                d.dismiss();
                if(a.isFinishing()||a.isDestroyed())return;
                save(a,i+1);
                selected.accept(i+1);
            }).setNegativeButton("取消",null).show();
    }
}
