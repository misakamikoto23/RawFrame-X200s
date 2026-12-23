package lab.x200s.raw;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** No Android dependency. Measurements are simulated HAL declarations. */
public final class PortableRateTest {
    private static void check(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private static PortableRate mode(int mp,int bits,boolean high,long min,long stall){
        return new PortableRate(mp*1_000_000L,bits,high,min,stall,0,false);
    }
    private static void choose(PortableRate balanced,PortableRate fast,PortableRate... choices){
        List<PortableRate> modes=Arrays.asList(choices);
        for(int i=0;i<choices.length;i++){
            check(modes.get(PortableRate.balanced(modes))==balanced,"balanced choice");
            check(Collections.min(modes)==fast,"speed choice");
            Collections.rotate(modes,1);
        }
    }
    public static void main(String[] args){
        check(PortableRate.balanced(Collections.emptyList())==-1,"JPEG only");
        PortableRate sensor=mode(12,16,false,33_366_666,0);
        PortableRate raw12=mode(12,12,false,33_333_333,0);
        PortableRate raw10=mode(12,10,false,33_333_333,0);
        choose(sensor,sensor,raw10,raw12,sensor);
        choose(raw12,raw12,raw10,raw12);
        PortableRate stalled=mode(12,16,false,16_666_667,50_000_000);
        check(stalled.interval()==66_666_667&&stalled.label().contains("15.0 fps"),"repeating stall");
        choose(raw12,raw12,raw12,stalled);
        PortableRate big=mode(50,16,true,133_000_000,75_000_000);
        PortableRate tiny=mode(1,10,false,8_333_333,0);
        PortableRate cropped=mode(8,12,false,16_666_667,0);
        choose(cropped,tiny,sensor,raw12,tiny,big,cropped);
        choose(sensor,tiny,sensor,tiny,big);
        choose(big,big,big);
        PortableRate noPeriod=mode(12,16,false,0,0);
        PortableRate high=mode(24,16,true,0,0);
        PortableRate noStall=mode(12,16,false,33_333_333,-1);
        check(!noPeriod.label().contains("fps")&&noStall.label().contains("传感器"),"honest unknowns");
        choose(noPeriod,noPeriod,noPeriod,high);
        choose(raw12,raw12,noPeriod,raw12,noStall);
        PortableRate conflict=new PortableRate(12_000_000,10,false,12_000_000,0,4095,false);
        PortableRate dynamic=new PortableRate(12_000_000,10,false,12_000_000,0,4095,true);
        choose(sensor,sensor,sensor,conflict);
        choose(dynamic,dynamic,sensor,conflict,dynamic);
        choose(conflict,conflict,conflict);
        PortableRate corrupt=mode(12,16,false,Long.MAX_VALUE,1_000_000);
        check(corrupt.interval()==Long.MAX_VALUE,"saturate period overflow");
        choose(sensor,sensor,sensor,corrupt);
        System.out.println("Portable RAW timing passed: speed, stall, DNG levels, size, partial metadata and ties");
    }
}
