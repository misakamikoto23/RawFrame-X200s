package lab.x200s.raw;

import java.io.IOException;
import java.util.*;

/** Simulate reordered callbacks and a delayed disk. No Camera2, file system or phone. */
final class RawWindowTest {
    static void check(boolean b){if(!b)throw new AssertionError();}
    interface Attempt { void run()throws IOException; }
    static void reject(Attempt a)throws Exception{
        try{a.run();throw new AssertionError("invalid pair accepted");}
        catch(IOException expected){}
    }
    static void sequence(int n,int depth,long seed)throws Exception{
        RawWindow<Long,Integer> q=new RawWindow<>(depth,n);
        Random rng=new Random(seed);
        List<Attempt> callbacks=new ArrayList<>();
        int saved=0,requested=0;
        RawWindow.Pair<Long,Integer> disk=null;
        while(saved<n){
            while(q.available()>0){
                RawWindow.Slot<Integer> s=q.reserve();
                check(s.index==requested++);
                long stamp=10000000000000000L+s.index*16789211L;
                callbacks.add(()->q.image(stamp,stamp));
                callbacks.add(()->q.result(s,stamp,s.index));
            }
            check(requested-saved<=depth&&requested<=n);
            if(!callbacks.isEmpty()&&(disk==null||rng.nextBoolean()))
                callbacks.remove(rng.nextInt(callbacks.size())).run();
            else if(disk!=null){
                check(disk.index==saved&&disk.result==saved);
                check(disk.image==10000000000000000L+saved*16789211L);
                check(q.take()==null&&q.writing());
                q.committed();saved++;disk=null;
            }
            if(disk==null)disk=q.take();
        }
        check(q.done()&&callbacks.isEmpty()&&q.available()==0);
    }
    public static void main(String[] args)throws Exception{
        int tests=0;
        for(int depth=1;depth<=12;depth++)for(int n:new int[]{3,8,16,32,48,64,115})
            for(int seed=0;seed<20;seed++){sequence(n,depth,seed);tests++;}
        RawWindow<Integer,Integer> q=new RawWindow<>(3,0);
        RawWindow.Slot<Integer> a=q.reserve(),b=q.reserve(),c=q.reserve();
        q.result(c,300,3);q.image(300,3);q.image(100,1);
        reject(()->q.image(100,2));reject(()->q.result(b,300,2));
        reject(()->q.result(a,500,1));check(q.take()==null);
        q.result(a,100,1);check(q.take().image==1);
        reject(()->q.image(100,1));reject(()->q.result(b,99,2));
        q.image(200,2);q.result(b,200,2);
        Set<Integer> closed=new HashSet<>();
        q.clear(i->check(closed.add(i)));
        check(closed.equals(new HashSet<>(Arrays.asList(2,3)))&&q.writing());
        q.committed();check(!q.writing());
        long mb=1024L*1024L;
        for(long px:new long[]{4000000,12000000,25000000,50000000}){
            int normal=RawWindow.depth(RawWindow.AUTO,px,512*mb,false);
            int fast=RawWindow.depth(RawWindow.FAST,px,512*mb,false);
            check(normal<=6&&fast>=normal&&fast<=12&&normal>=1);
            check(RawWindow.depth(RawWindow.SERIAL,px,512*mb,false)==1);
            check(RawWindow.depth(RawWindow.FAST,px,512*mb,true)<=normal);
        }
        check(RawWindow.duration(12_000_000,1_000_000_000,3_000_000)==12_000_000);
        check(RawWindow.duration(0,80_000_000,80_000_000)==80_000_000);
        check(RawWindow.duration(10_000_000,1_000_000_000,2_000_000)<
              RawWindow.duration(10_000_000,1_000_000_000,80_000_000));
        System.out.println("RawWindow passed "+tests+" interleavings, bounded writer lifetime, bad stamps and shutter limits");
    }
}
