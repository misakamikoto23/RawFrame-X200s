package lab.x200s.raw;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.function.Consumer;

/** One ordered, bounded window per capture. Only the camera looper mutates it.
 * Each slot accounts for one pending request, unmatched callback pair or disk write.
 * Only a sensor timestamp match releases a pair. Queue position never substitutes for one. */
final class RawWindow<I,R> {
    static final int AUTO=0,FAST=1,SERIAL=2;
    static final long MB=1024L*1024L;
    static int depth(int mode,long pixels,long heapBytes,boolean lowRam){
        if(mode==SERIAL||pixels<1||pixels>32000000L)return 1;
        // Assume two bytes per site, padding and per-buffer overhead. Android
        // also needs its own producer buffers, the preview and a DNG scratch plane.
        long per=pixels*2+MB;
        long cap=lowRam?48*MB:mode==FAST?288*MB:160*MB;
        long budget=Math.min(cap,Math.max(0,heapBytes)/(mode==FAST?1:2));
        return (int)Math.max(1,Math.min(mode==FAST?12:6,budget/per));
    }
    static long duration(long minNs,long maxNs,long shutterNs){
        long minimum=minNs>0?minNs:16_666_667L;
        return Math.min(maxNs,Math.max(minimum,shutterNs+Math.min(500_000L,maxNs-shutterNs)));
    }
    static final class Slot<R>{
        final int index;
        long timestamp=-1;
        R result;
        Slot(int i){index=i;}
    }
    static final class Pair<I,R>{
        final int index;final I image;final R result;
        Pair(Slot<R> slot,I frame){index=slot.index;image=frame;result=slot.result;}
    }
    private final int capacity,goal;
    private final ArrayDeque<Slot<R>> order=new ArrayDeque<>();
    private final HashMap<Long,I> images=new HashMap<>();
    private final HashMap<Long,Slot<R>> stamps=new HashMap<>();
    private int sent,written;
    private long last=-1;
    private boolean writing;
    RawWindow(int capacity,int goal){
        if(capacity<1||goal<0)throw new IllegalArgumentException();
        this.capacity=capacity;this.goal=goal;
    }
    int available(){
        int free=capacity-(sent-written);
        return goal==0?free:Math.min(free,goal-sent);
    }
    Slot<R> reserve(){
        if(available()<=0)throw new IllegalStateException();
        Slot<R> slot=new Slot<>(sent++);order.add(slot);return slot;
    }
    void result(Slot<R> slot,long time,R value)throws IOException{
        if(time<0||time<=last||value==null||slot.result!=null||!order.contains(slot)||stamps.containsKey(time))
            throw new IOException("拍摄参数时间戳缺失或重复");
        for(Slot<R> other:order)if(other.result!=null&&
                (other.index<slot.index?other.timestamp>=time:other.timestamp<=time))
            throw new IOException("传感器时间戳与快门顺序不一致");
        slot.result=value;slot.timestamp=time;stamps.put(time,slot);
    }
    // Ownership transfers only if this returns normally.
    void image(long time,I image)throws IOException{
        if(time<0||time<=last||images.containsKey(time)||images.size()>=order.size())
            throw new IOException("RAW 时间戳异常或重复");
        images.put(time,image);
    }
    Pair<I,R> take(){
        Slot<R> first=order.peek();
        if(writing||first==null||first.result==null||!images.containsKey(first.timestamp))return null;
        order.remove();stamps.remove(first.timestamp);last=first.timestamp;writing=true;
        return new Pair<>(first,images.remove(last));
    }
    void committed(){
        if(!writing)throw new IllegalStateException();
        written++;writing=false;
    }
    boolean writing(){return writing;}
    boolean done(){return goal!=0&&written==goal;}
    int written(){return written;}
    void clear(Consumer<I> release){
        for(I image:images.values())release.accept(image);
        images.clear();stamps.clear();order.clear();
    }
}
