package lab.x200s.raw;

import java.nio.ByteBuffer;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Desktop test. Compile with the app sources and android.jar, then run with
 * java -cp <classes> lab.x200s.raw.PlaybackLutsTest. No Android runtime or media. */
public final class PlaybackLutsTest {
    private static void check(boolean ok,String message){
        if(!ok)throw new AssertionError(message);
    }
    private static void await(Semaphore event){
        try{check(event.tryAcquire(5,TimeUnit.SECONDS),"worker timeout");}
        catch(InterruptedException e){throw new AssertionError(e);}
    }
    public static void main(String[] args)throws Exception{
        final Thread ui=Thread.currentThread();
        final int standard=LookCatalog.STANDARD_709;
        final LogProfile rf=LogProfile.RFLOG,sony=LogProfile.SLOG3;
        final Semaphore entered=new Semaphore(0),resume=new Semaphore(0),render=new Semaphore(0);
        final LinkedBlockingQueue<Integer> built=new LinkedBlockingQueue<>();
        final AtomicReference<Throwable> problem=new AtomicReference<>();
        PlaybackLuts.Source slow=(p,i,ev)->{
            check(Thread.currentThread()!=ui,"LUT generated on caller thread");
            built.add(ev);entered.release();await(resume);
            return ByteBuffer.allocateDirect(33*33*33*4).putInt(0,ev);
        };
        PlaybackLuts view=new PlaybackLuts(slow,render::release,problem::set);
        try{
            view.setLook(rf,standard,-3);
            await(entered);
            for(int i=0;i<1000;i++)view.setLook(rf,standard,i%61-30);
            view.setLook(rf,standard,7);
            resume.release(2);await(render);await(render);
            check(view.current().matches(rf,standard,7)&&view.current().bytes.getInt(0)==7,"last EV lost");
            check(built.size()==2&&built.remove()==-3&&built.remove()==7,"stale drag queue");
            await(entered);

            PlaybackLuts.Look last=view.current();
            view.setLook(rf,0,7);await(render);
            check(view.current().matches(rf,0,0)&&view.current().bytes==null,"gray was graded");
            view.setLook(rf,standard,7);await(render);
            check(view.current()==last&&built.isEmpty(),"A/B comparison rebuilt a LUT");

            view.setLook(sony,1,-40);await(entered);
            view.setLook(sony,0,-30);await(render);
            view.setLook(rf,standard,45);
            resume.release();await(entered);
            check(view.current().matches(sony,0,0),"superseded look replaced the original");
            resume.release();await(render);
            check(view.current().matches(rf,standard,30),"high clamp or profile");
            check(built.size()==2&&built.remove()==-30&&built.remove()==30,"EV limits");

            view.setLook(rf,standard,0);await(entered);resume.release();await(render);
            check(view.current().matches(rf,standard,0),"reset failed");
            check(problem.get()==null,"unexpected worker exception");
        }finally{view.close();}
        view.setLook(rf,standard,13);
        check(view.current()==null,"closed viewer accepted work");
        check(LookCatalog.evText(7).equals("+0.7")&&LookCatalog.evText(-10).equals("-1.0")
                &&LookCatalog.evText(0).equals("0.0"),"export label");
        Semaphore bad=new Semaphore(0);
        try(PlaybackLuts invalid=new PlaybackLuts((p,i,e)->null,render::release,e->bad.release())){
            invalid.setLook(sony,1,10);await(bad);
            check(invalid.current()==null,"invalid LUT published");
        }
        System.out.println("Playback EV passed: drag, A/B, stale replacement, clamp, reset, shutdown, invalid LUT");
    }
}
