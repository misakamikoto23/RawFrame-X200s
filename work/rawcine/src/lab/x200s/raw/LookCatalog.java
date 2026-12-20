package lab.x200s.raw;

/** Stable IDs in preferences and frame tables are independent of display order. */
final class LookCatalog {
    static final String[] NAMES={"灰片","Soft 709","Amber","Mono","Air","Teal","Neon","Bleach",
        "Portrait","Chrome","Neg D","Neg T","Print","50D","500T","K64"};
    static final int[] ORDER={0,1,13,14,15,10,11,12,2,3,4,5,6,7,8,9};
    static String token(int id){return id==0?"Log":NAMES[id].replace(" ","");}
    static String legend(){
        StringBuilder out=new StringBuilder();
        for(int i=0;i<NAMES.length;i++){if(i>0)out.append(' ');out.append(i).append('=').append(token(i));}
        return out.toString();
    }
    private LookCatalog(){}
}
