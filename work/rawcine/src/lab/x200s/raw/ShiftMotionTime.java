package lab.x200s.raw;

/** Integer nanoseconds throughout. Negative timestamps denote missing metadata.
 * Camera2 reports exposure start at the first active row. Rolling shutter skew
 * is first to one-past-last, so half the skew estimates the array center. */
final class ShiftMotionTime {
    final long firstMid,centerMid,mid,begin,end;
    ShiftMotionTime(long start,long exposure,long skew){
        firstMid=exposure>0?plus(start,exposure/2):-1;
        begin=skew<0?start:plus(start,skew/2);
        centerMid=skew<0?-1:plus(firstMid,skew/2+((exposure&skew)&1));
        mid=skew<0?firstMid:centerMid;
        end=exposure>0?plus(begin,exposure):-1;
    }
    private static long plus(long a,long b){
        return a>=0&&b>=0&&a<=Long.MAX_VALUE-b?a+b:-1;
    }
    boolean available(){return mid>=0&&end>=0;}
    String reference(){return !available()?"":centerMid>=0?"center_estimate":"first_row";}

    /** No extrapolated values. A nearest sample may be outside the integration
     * window. Record signed distance, actual coverage and bracketing separately. */
    static final class Match {
        private final ShiftMotionTime window;
        final boolean comparable;
        long nearest=-1,before=-1,after=-1;
        int inside;
        Match(ShiftMotionTime w,boolean sameClock){
            window=w;comparable=sameClock&&w.available();
        }
        void add(long ns){
            if(!comparable||ns<0)return;
            if(ns>=window.begin&&ns<window.end)inside++;
            if(ns<=window.mid&&ns>before)before=ns;
            if(ns>=window.mid&&(after<0||ns<after))after=ns;
            nearest=before<0?after:after<0||window.mid-before<=after-window.mid?before:after;
        }
        boolean bracketed(){return before>=0&&after>=0;}
        Long delta(){return nearest<0?null:nearest-window.mid;}
    }
}
