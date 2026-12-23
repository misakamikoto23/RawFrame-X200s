package lab.x200s.raw;

/** Stable IDs in preferences and frame tables are independent of display order. */
final class LookCatalog {
    static final int STANDARD_709=16,EV_MIN=-30,EV_MAX=30;
    static final String[] NAMES={"灰片","Soft 709","Amber","Mono","Air","Teal","Neon","Bleach",
        "Portrait","Chrome","Neg D","Neg T","Print","50D","500T","K64","Standard 709"};
    static final int[] ORDER={0,1,STANDARD_709,13,14,15,10,11,12,2,3,4,5,6,7,8,9};
    static int clampEv(int evTenths){return Math.max(EV_MIN,Math.min(EV_MAX,evTenths));}
    static String evText(int evTenths){
        int ev=clampEv(evTenths),magnitude=Math.abs(ev);
        return (ev>0?"+":ev<0?"-":"")+(magnitude/10)+"."+(magnitude%10);
    }
    static String token(int id){return id==0?"Log":NAMES[id].replace(" ","");}
    static String legend(){
        StringBuilder out=new StringBuilder();
        for(int i=0;i<NAMES.length;i++){if(i>0)out.append(' ');out.append(i).append('=').append(token(i));}
        return out.toString();
    }
    private LookCatalog(){}
}
