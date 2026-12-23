package lab.x200s.raw;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.LinkedHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent preview derived from the actual P010 signal, before HEVC encode.
 * Only a decimated copy crosses threads. No display transform enters the master.
 */
public final class LogMonitor extends View {
    final RawBalance balance=new RawBalance();
    private static final int W=640,H=360,SW=180,SH=128;
    // Stored in the same low byte as the conventional 1–100% Log luma thresholds.
    static final int RAW_ZEBRA=101,RAW_PERCENT=98;
    private static final ThreadPoolExecutor DISPLAY=new ThreadPoolExecutor(0,1,3,TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),r->new Thread(r,"Log monitor"));
    private static native boolean downsample(ByteBuffer input,int width,int height,ByteBuffer sampled);
    private static native int rawClip(ByteBuffer raw,int offset,int stride,int cropX,int cropY,int cfa,
                                      int white,float b0,float b1,float b2,float b3,int percent,ByteBuffer mask);
    private static native boolean convert(ByteBuffer sampled,ByteBuffer rgba,ByteBuffer cube,ByteBuffer scope,
                                          int zebra,ByteBuffer rawMask,boolean bt2020);
    private static ByteBuffer direct(int bytes){
        return ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
    }
    private final ByteBuffer sampled=direct(W*H*4), pixels=direct(W*H*4), scope=direct(SW*SH*4),
            rawMask=direct(W*H);
    private static final class Cube {
        // Keep the zero-EV live monitor independent of playback's small LRU.
        private static final ByteBuffer[][] cache=new ByteBuffer[LogProfile.values().length][LookCatalog.NAMES.length];
        private static final int EV_LIMIT=4;
        private static final LinkedHashMap<Integer,ByteBuffer> adjusted=new LinkedHashMap<>(8,.75f,true);
        static synchronized ByteBuffer get(LogProfile profile,int look){
            if(look==0)return null;
            ByteBuffer[] row=cache[profile.ordinal()];
            if(row[look]==null)row[look]=build(profile,look,0);
            return row[look];
        }
        static ByteBuffer get(LogProfile profile,int look,int ev){
            if(look==0||ev==0)return get(profile,look);
            int key=(profile.ordinal()*LookCatalog.NAMES.length+look)*(LookCatalog.EV_MAX-LookCatalog.EV_MIN+1)
                    +ev-LookCatalog.EV_MIN;
            synchronized(adjusted){
                ByteBuffer entry=adjusted.get(key);
                if(entry==null){
                    entry=build(profile,look,ev);
                    if(adjusted.size()>=EV_LIMIT)adjusted.remove(adjusted.keySet().iterator().next());
                    adjusted.put(key,entry);
                }
                return entry;
            }
        }
        private static double display(double scene){
            // Smooth highlight roll-off above 0.5, followed by the Rec.709 OETF.
            double x=scene<=.5?Math.max(0,scene):1-.25/scene;
            return x<.018?4.5*x:1.099*Math.pow(x,.45)-.099;
        }
        private static double standard(double scene){
            // Match value (.75) and slope (2/3) at the knee. Highlights approach
            // white asymptotically. Use the continuous Rec.709 OETF at the toe.
            if(scene<=0)return 0;
            double x=scene<=.75?1.5*scene/(1+2*scene/3):1-.25/(1+8*(scene-.75)/3);
            return x<.018053968510807?4.5*x:1.09929682680944*Math.pow(x,.45)-.09929682680944;
        }
        private static int channel(double x){
            return Math.max(0,Math.min(255,(int)Math.round(255*x)));
        }
        private static double smooth(double x){
            x=Math.max(0,Math.min(1,x));
            return x*x*(3-2*x);
        }
        private static double bounded(double v){
            // Unit-slope joins and asymptotic ends, preserving highlight and shadow separation.
            if(v<.012)v=.012/(1+(.012-v)/.012);
            if(v>.975)v=1-.025/(1+(v-.975)/.025);
            return v;
        }
        private static void creative(double r,double g,double b,int look,double[] rgb){
            // Continuous RGB hue-sector weights vanish on neutrals. The orange mask is
            // strongest for red > green > blue and fades before highly saturated reds.
            double red=Math.max(0,r-Math.max(g,b)),green=Math.max(0,g-Math.max(r,b));
            double blue=Math.max(0,b-Math.max(r,g)),cyan=Math.max(0,Math.min(g,b)-r);
            double yellow=Math.max(0,Math.min(r,g)-b),magenta=Math.max(0,Math.min(r,b)-g);
            double orange=2*Math.max(0,Math.min(r-g,g-b));
            double skin=smooth((orange-.025)/.195)*(1-smooth((r-b-.38)/.34));
            double y=.2126*r+.7152*g+.0722*b,t=y*(1-y),p=2*y-1,m=4*t;
            double lo=m*(1-y),hi=m*y,dr=r-y,dg=g-y,db=b-y;
            double a,s;
            switch(look){
                case 4: // Sunny Sky: raised midtones, softer foliage, clear cyan skies.
                    a=.036+.946*(y+t*(.49-.13*p));s=.78+.07*m;
                    r=a+s*dr-.064*green-.080*blue-.032*cyan+.017*yellow+.005*(1-y)-.025*lo+.040*red;
                    g=a+s*dg+.035*blue+.025*green+.030*cyan+.010*(1-y)+.014*m;
                    b=a+s*db+.190*green+.018*blue+.069*yellow+.020*(1-y)+.022*m;
                    break;
                case 5: // Teal Orange: cyan shadows with restrained saturation in skin hues.
                    a=.011+.972*(y+t*(.025+.38*p));s=1.02-.20*skin;
                    r=a+s*dr-.070*lo+.059*hi+.095*orange+.038*red-.059*green+.013*y;
                    g=a+s*dg+.045*lo+.012*hi+.014*orange+.044*blue-.047*green;
                    b=a+s*db+.074*lo-.077*hi-.066*orange+.165*green+.046*cyan-.025*y;
                    break;
                case 6: // Neon Night: deep toe, cooler greens, luminous violet and pink.
                    a=.002+.977*(y+t*(-.09+.54*p));s=1.12+.06*m;
                    r=a+s*dr-.014*lo+.094*hi+.012*y+.128*red+.168*blue+.182*magenta-.055*cyan;
                    g=a+s*dg+.029*lo-.091*hi-.032*y-.086*red-.090*blue-.140*green+.079*cyan;
                    b=a+s*db+.128*lo+.114*hi+.014*y+.104*blue+.154*red+.242*green+.118*cyan;
                    break;
                case 7: // Bleach Bypass: steel shadows, silver highlights, residual warm reds.
                    a=.011+.971*(y+t*(-.028+.71*p));s=.39+.068*red-.092*m;
                    r=a+s*dr-.037*lo-.014*hi+.050*red+.024*yellow-.075*green;
                    g=a+s*dg+.003*lo+.009*hi+.006*y+.014*cyan-.055*green;
                    b=a+s*db+.045*lo+.019*hi+.010*y+.025*cyan+.016*blue+.025*yellow;
                    break;
                case 8: // Peach Portrait: gentler warm midtones, cream highlights.
                    a=.031+.943*(y+t*(.245-.102*p));s=.856-.108*skin;
                    r=a+s*dr+.028*m+.019*y+.022*skin+.074*red+.032*yellow;
                    g=a+s*dg+.001*m-.007*y+.010*skin-.040*green-.017*red;
                    b=a+s*db+.016*lo-.045*hi-.043*y+.021*skin+.026*red+.047*green;
                    break;
                default: // Vintage Chrome: deep blacks, strong reds, dark green foliage.
                    a=.002+.979*(y+t*(.055+.62*p));s=1.22-.11*m;
                    r=a+s*dr-.006*lo+.021*hi+.006*y+.117*red-.098*green+.059*yellow+.015*magenta;
                    g=a+s*dg+.028*lo+.009*hi+.010*y-.190*green-.071*red-.063*blue;
                    b=a+s*db+.016*lo-.052*hi-.014*y-.041*red-.026*green+.065*blue-.094*yellow;
            }
            rgb[0]=bounded(r);rgb[1]=bounded(g);rgb[2]=bounded(b);
        }
        // Original colour-only film approximations. A sigmoid on log exposure models
        // normalized layer density with toe and shoulder; no grain or spatial effects.
        private static double layer(double exposure,double midpoint,double slope){
            if(exposure<=0)return 0;
            double d=Math.pow(exposure/midpoint,slope);
            return d/(1+d);
        }
        // Original interpretations. The negative responses are normalized rising
        // density after base subtraction. A slower component adds highlight latitude.
        // Source RGB is already white-balanced. These curves do not set WB or ISO.
        private static double negative(double x,double mid,double slope,double slow){
            return (1-slow)*layer(x,mid,slope)+slow*layer(x,mid*4.2,.79);
        }
        private static final double DARK_SLIDE=Math.pow(10,-3.15/2.25);
        private static double slide(double x,double mid,double slope){
            // Falling reversal density, then relative projected transmission.
            // The assumed display gamma and black normalization are creative choices.
            double density=.20+3.15*(1-layer(x,mid,slope));
            double projected=Math.pow(10,(.20-density)/2.25);
            return (projected-DARK_SLIDE)/(1-DARK_SLIDE);
        }
        private static void stock(double r,double g,double b,int look,double[] rgb){
            double a,c,d;
            if(look==13){ // 50D, daylight negative
                a=negative(.945*r+.045*g+.010*b,.192,.986,.12);
                c=negative(.029*r+.950*g+.021*b,.195,.976,.12);
                d=negative(.011*r+.061*g+.928*b,.199,.959,.12);
            }else if(look==14){ // 500T, tungsten negative
                a=negative(.930*r+.056*g+.014*b,.216,1.096,.29);
                c=negative(.046*r+.928*g+.026*b,.198,1.046,.29);
                d=negative(.016*r+.074*g+.910*b,.183,.951,.29);
            }else{ // K64, daylight reversal
                a=slide(.948*r+.042*g+.010*b,.085,1.700);
                c=slide(.031*r+.946*g+.023*b,.088,1.657);
                d=slide(.012*r+.066*g+.922*b,.091,1.614);
            }
            double y=.2126*a+.7152*c+.0722*d,t=y*(1-y),curve=t*(2*y-1);
            double dr=a-y,dg=c-y,db=d-y,lo=4*t*(1-y),hi=4*t*y;
            double red=Math.max(0,a-Math.max(c,d)),leaf=Math.max(0,c-Math.max(a,d));
            double blue=Math.max(0,d-Math.max(a,c));
            if(look==13){
                double skin=smooth(11*Math.max(0,Math.min(a-c,c-d)));
                double base=.010+.985*(y+.19*curve),s=1.09-.13*skin;
                r=base+s*dr-.026*dg+.011*hi+.018*skin-.041*blue;
                g=base+s*dg+.016*dr+.006*lo+.028*blue+.032*leaf;
                b=base+s*db+.021*dg+.014*lo-.014*hi-.054*leaf+.024*blue;
            }else if(look==14){
                double lamp=Math.max(0,a-d)*smooth(2*y);
                double base=.006+.985*(y+.21*curve),s=1.17-.24*y;
                r=base+s*dr-.032*lo+.045*hi+.108*lamp-.053*blue;
                g=base+s*dg-.020*lo+.020*hi-.056*red+.073*blue;
                b=base+s*db+.112*lo-.051*hi-.062*lamp+.082*leaf+.051*blue;
            }else{
                double base=.001+.993*y,s=1.055+.16*t;
                r=base+s*dr+.091*red-.042*leaf+.030*hi;
                g=base+s*dg-.086*red-.070*leaf-.097*blue+.008*hi;
                b=base+s*db-.026*red-.072*leaf+.093*blue-.029*hi;
            }
            rgb[0]=bounded(r);rgb[1]=bounded(g);rgb[2]=bounded(b);
        }
        private static void film(double r,double g,double b,int look,double[] rgb){
            if(look>=13){stock(r,g,b,look,rgb);return;}
            // Layer sensitivity overlaps are mixed before the nonlinear response.
            // Staggered midpoint/slope pairs create subtle channel crossover.
            double a,c,d;
            if(look==10){
                a=layer(.921*r+.063*g+.016*b,.217,.826);
                c=layer(.038*r+.927*g+.035*b,.209,.790);
                d=layer(.016*r+.087*g+.897*b,.214,.774);
            }else if(look==11){
                a=layer(.919*r+.064*g+.017*b,.277,1.035);
                c=layer(.046*r+.918*g+.036*b,.253,.985);
                d=layer(.027*r+.112*g+.861*b,.213,.886);
            }else{
                a=layer(.958*r+.032*g+.010*b,.231,1.025);
                c=layer(.020*r+.960*g+.020*b,.231,1.025);
                d=layer(.006*r+.061*g+.933*b,.231,1.025);
            }
            double y=.2126*a+.7152*c+.0722*d,t=y*(1-y),curve=t*(2*y-1);
            double dr=a-y,dg=c-y,db=d-y,lo=4*t*(1-y),hi=4*t*y;
            if(look==10){
                // Daylight Negative: mild print contrast, cyan shadows, softer warm hues.
                double skin=smooth(12*Math.max(0,Math.min(a-c,c-d)));
                double leaf=Math.max(0,c-Math.max(a,d));
                double base=.029+.933*(y+.11*curve),s=.99-.17*skin;
                r=base+s*dr-.048*dg-.056*lo+.048*hi+.012*skin;
                g=base+s*dg+.040*dr+.022*lo+.011*hi+.006*skin;
                b=base+s*db-.029*dr+.028*lo-.052*hi+.122*leaf+.010*skin;
            }else if(look==11){
                // Tungsten Negative: blue shadows, restrained yellow, warm practicals.
                double amber=Math.max(0,Math.min(a,c)-d);
                double base=.009+.974*(y+.30*curve);
                r=base+1.10*dr-.042*dg+.039*db-.040*lo+.032*hi+.054*amber;
                g=base+1.016*dg-.022*dr+.010*db+.001*lo-.025*hi-.070*amber;
                b=base+.97*db-.041*dr+.069*lo-.045*hi+.178*amber;
            }else{
                // Cinema Print: stronger print contrast and dye separation. The cool/warm
                // shift crosses zero at middle density and fades at both endpoints.
                double base=.003+.992*(y+.56*curve),s=1.12+.72*t;
                r=base+s*dr+.065*(dg-db)+.220*curve;
                g=base+s*dg+.028*(db-dr)+.024*curve;
                b=base+s*db+.032*(dr-dg)-.208*curve;
            }
            rgb[0]=bounded(r);rgb[1]=bounded(g);rgb[2]=bounded(b);
        }
        private static void fill(LogProfile profile,int look,int ev,ByteBuffer bytes,FloatBuffer floats){
            double[] v=new double[33];
            double[] rgb=new double[3];
            // Native tetrahedral interpolation uses code >> 5 and code & 31.
            // Uniform gain in scene light commutes with the linear gamut matrix.
            // Apply it once per axis value, before all display or film responses.
            double gain=Math.pow(2,ev/10.);
            for(int i=0;i<33;i++)v[i]=profile.decode(Math.min(1023,i*32))*gain;
            double[] m=profile.inverseMatrix;
            for(double z:v)for(double y:v)for(double x:v){
                double r=m[0]*x+m[1]*y+m[2]*z;
                double g=m[3]*x+m[4]*y+m[5]*z;
                double blue=m[6]*x+m[7]*y+m[8]*z;
                if(look==LookCatalog.STANDARD_709){
                    r=standard(r);g=standard(g);blue=standard(blue);
                }else if(look>=10){
                    film(r,g,blue,look,rgb);
                    r=rgb[0];g=rgb[1];blue=rgb[2];
                }else if(look==3){
                    // Monochrome from linear luminance; strictly increasing S-curve.
                    double u=display(.2126*r+.7152*g+.0722*blue);
                    r=g=blue=.006+.988*(u+.66*u*(1-u)*(2*u-1));
                }else{
                    r=display(r);g=display(g);blue=display(blue);
                    if(look>=4){
                        creative(r,g,blue,look,rgb);
                        r=rgb[0];g=rgb[1];blue=rgb[2];
                    }
                    if(look==2){
                        // Lift the toe; transition from cool shadows to amber highlights.
                        double l=.2126*r+.7152*g+.0722*blue;
                        double t=Math.max(0,Math.min(1,(l-.10)/.80));
                        t=t*t*(3-2*t);
                        r=.026+.934*(l+.92*(r-l))-.009+.044*t;
                        g=.026+.934*(l+.92*(g-l))+.002+.006*t;
                        blue=.026+.934*(l+.92*(blue-l))+.026-.064*t;
                    }
                }
                if(floats!=null)floats.put((float)r).put((float)g).put((float)blue).put(1f);
                else bytes.putInt(0xff000000|(channel(blue)<<16)|(channel(g)<<8)|channel(r));
            }
        }
        private static ByteBuffer build(LogProfile profile,int look,int ev){
            ByteBuffer b=direct(33*33*33*4);
            fill(profile,look,ev,b,null);
            b.flip();return b;
        }
    }

    private static void checkLook(LogProfile profile,int look){
        if(profile==null||look<1||look>=LookCatalog.NAMES.length)
            throw new IllegalArgumentException("Invalid Log profile or look");
    }

    /** New full-precision RGBA lattice for each export job. R varies fastest.
     * A direct Log pass-through needs no lattice. Call once per look, off the UI thread.
     */
    public static FloatBuffer exportLut(LogProfile profile,int look){
        return exportLut(profile,look,0);
    }
    public static FloatBuffer exportLut(LogProfile profile,int look,int evTenths){
        if(look==0)return null;
        checkLook(profile,look);
        FloatBuffer b=direct(33*33*33*4*4).asFloatBuffer();
        Cube.fill(profile,look,LookCatalog.clampEv(evTenths),null,b);
        b.flip();return b;
    }

    static ByteBuffer playbackLut(LogProfile profile,int look){
        return playbackLut(profile,look,0);
    }
    static ByteBuffer playbackLut(LogProfile profile,int look,int evTenths){
        if(look==0)return null;
        checkLook(profile,look);
        return Cube.get(profile,look,LookCatalog.clampEv(evTenths)).asReadOnlyBuffer().order(ByteOrder.nativeOrder());
    }
    private final AtomicBoolean active=new AtomicBoolean();
    private final Object handoff=new Object();
    private LogProfile profile=LogProfile.SLOG3;
    private volatile int epoch,options,rendered;
    private volatile boolean ready;
    private int pendingOptions,shownOptions,pendingChannels,shownChannels;
    private boolean grid;
    private Bitmap frame,trace;
    private final Matrix transform=new Matrix(), inverse=new Matrix();
    private int sensorDegrees=90;

    void setRotationDegrees(int degrees){
        sensorDegrees=degrees;
        invalidate();
    }
    private final Paint filter=new Paint(Paint.FILTER_BITMAP_FLAG),ink=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF scopeBox=new RectF();
    private final float dp;
    private final int slop;
    private boolean tracking;
    private LiveView.FocusListener listener;
    private float x0,y0,focusX,focusY;
    private long focusAt=-2000;
    private static final int LOOK_MASK=31<<8,WAVE=1<<13;
    public LogMonitor(Context c){
        super(c);
        // Only this P010/RAW view uses JNI. The portable preview shares the Java
        // LUT builder, including on installations with no librawcodec.
        System.loadLibrary("rawcodec");
        dp=getResources().getDisplayMetrics().density;
        slop=ViewConfiguration.get(c).getScaledTouchSlop();
        setBackgroundColor(Color.BLACK);
        setContentDescription("Log 取景器，点按对焦");
    }
    /** UI thread. 0 direct, 1 Soft 709, 2–9 creative, 10–15 film, 16 Standard 709. */
    public void setOptions(LogProfile next,int look,boolean wave,int zebra){
        final LogProfile target=next==null?LogProfile.SLOG3:next;
        final int style=Math.min(LookCatalog.NAMES.length-1,Math.max(0,look));
        int state=(style<<8)|(wave?WAVE:0)|(zebra==RAW_ZEBRA?RAW_ZEBRA:Math.min(100,Math.max(0,zebra)));
        boolean change;
        synchronized(handoff){
            if(profile==target&&options==state)return;
            change=profile!=target||((state^options)&LOOK_MASK)!=0||
                    ((options&255)==RAW_ZEBRA&&(state&255)!=RAW_ZEBRA);
            profile=target;options=state;epoch++;ready=false;
        }
        if(change){
            // Do not leave an image interpreted in the previous gamut on screen.
            frame=null;trace=null;tracking=false;focusAt=-2000;
            if(style!=0)DISPLAY.execute(()->Cube.get(target,style));
        }
        postInvalidateOnAnimation();
    }
    public void setGrid(boolean on){grid=on;invalidate();}
    public int renderedFrames(){return rendered;}
    public void setFocusListener(LiveView.FocusListener l){
        listener=l;setClickable(l!=null);if(l==null)tracking=false;
    }
    public void clearFrame(){
        synchronized(handoff){epoch++;ready=false;}
        frame=null;trace=null;tracking=false;focusAt=-2000;invalidate();
    }

    /** Called before returning the direct P010 input buffer to the encoder. The
     * source is read from offset 0, independently of the position of the buffer.
     * If a monitor draw is still outstanding, skip only this preview update.
     */
    public void push(ByteBuffer p010,int width,int height,ByteBuffer raw,int rawStride,
                     int cropX,int cropY,int cfa,float[] black,int white,LogProfile encoded){
        if(p010==null||ready||!active.compareAndSet(false,true))return;
        final int generation,opts;
        final LogProfile signal;
        synchronized(handoff){generation=epoch;opts=options;signal=profile;}
        boolean queued=false;
        try{
            if(signal!=encoded||ready||!downsample(p010,width,height,sampled))return;
            // The camera owns raw. Read it synchronously while the Image is alive. The
            // display worker receives a separate 640x360 bit mask, never the Image.
            final boolean checkRaw=(opts&255)==RAW_ZEBRA;
            final int channels=checkRaw&&raw!=null&&raw.isDirect()&&black!=null&&black.length==4&&
                    (cropY+6L*H-1)*rawStride+2L*(cropX+6L*W)<=raw.remaining()?
                    rawClip(raw,raw.position(),rawStride,cropX,cropY,cfa,white,
                            black[0],black[1],black[2],black[3],RAW_PERCENT,rawMask):-1;
            DISPLAY.execute(()->{
                try{
                    if(generation!=epoch)return;
                    if(!convert(sampled,pixels,Cube.get(signal,(opts&LOOK_MASK)>>8),
                            (opts&WAVE)!=0?scope:null,checkRaw?0:opts&255,channels>=0?rawMask:null,signal==LogProfile.RFLOG))return;
                    synchronized(handoff){
                        if(generation!=epoch)return;
                        pendingOptions=opts;pendingChannels=channels;
                        ready=true;
                    }
                    postInvalidateOnAnimation();
                }finally{active.set(false);}
            });
            queued=true;
        }finally{if(!queued)active.set(false);}
    }
    @Override protected void onDraw(Canvas c){
        super.onDraw(c);
        // The worker cannot reuse either output plane until both copies are complete.
        if(ready){
            if(frame==null)frame=Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888);
            pixels.rewind();frame.copyPixelsFromBuffer(pixels);
            shownOptions=pendingOptions;shownChannels=pendingChannels;
            if((shownOptions&WAVE)!=0){
                if(trace==null)trace=Bitmap.createBitmap(SW,SH,Bitmap.Config.ARGB_8888);
                scope.rewind();trace.copyPixelsFromBuffer(scope);
            }
            rendered++;ready=false;
        }
        int w=getWidth(),h=getHeight();
        if(frame==null||w<1||h<1)return;
        int rotation=sensorDegrees-FinderRotation.degrees(this);
        int sourceWidth=rotation%180==0?W:H,sourceHeight=rotation%180==0?H:W;
        float scale=Math.min(w/(float)sourceWidth,h/(float)sourceHeight);
        transform.setTranslate(-W*.5f,-H*.5f);
        transform.postRotate(rotation);transform.postScale(scale,scale);
        transform.postTranslate(w*.5f,h*.5f);
        c.drawBitmap(frame,transform,filter);
        float left=(w-sourceWidth*scale)*.5f,top=(h-sourceHeight*scale)*.5f,right=w-left,bottom=h-top;
        if(grid){
            ink.setStyle(Paint.Style.STROKE);
            ink.setColor(0x69ffffff);ink.setStrokeWidth(Math.max(1f,dp*.45f));
            for(int i=1;i<=2;i++){
                float x=left+(right-left)*i/3f,y=top+(bottom-top)*i/3f;
                c.drawLine(x,top,x,bottom,ink);c.drawLine(left,y,right,y,ink);
            }
        }
        if((shownOptions&options&WAVE)!=0&&trace!=null)drawWave(c,left,bottom,right-left,bottom-top);
        if((shownOptions&255)==RAW_ZEBRA&&(options&255)==RAW_ZEBRA)
            drawRawChannels(c,right,top,right-left,bottom-top);
        drawFocus(c,w,h);
    }
    private static final String[] CHANNELS={"R","G","B"};
    private static final int[] CHANNEL_INK={0xffff5555,0xff45e887,0xff61a8ff};
    private void drawRawChannels(Canvas c,float right,float top,float span,float height){
        if(height<132*dp||span<112*dp)return;
        float x=right-104*dp,y=top+49*dp;
        ink.setStyle(Paint.Style.FILL);ink.setColor(0xda0a0e11);
        c.drawRoundRect(x,y,x+96*dp,y+21*dp,5*dp,5*dp,ink);
        ink.setTextAlign(Paint.Align.CENTER);ink.setTextSize(10*dp);
        ink.setColor(0xffeceff3);
        if(shownChannels<0){
            c.drawText("RAW 无数据",x+48*dp,y+14*dp,ink);return;
        }
        c.drawText("RAW "+RAW_PERCENT+"%",x+27*dp,y+14*dp,ink);
        for(int i=0;i<3;i++){
            float cx=x+(59+14*i)*dp;
            boolean hot=(shownChannels&(1<<i))!=0;
            if(hot){
                ink.setColor(CHANNEL_INK[i]);
                c.drawRoundRect(cx-6*dp,y+3*dp,cx+6*dp,y+18*dp,2*dp,2*dp,ink);
            }
            ink.setColor(hot?0xff0a0e11:0xff9da3aa);
            c.drawText(CHANNELS[i],cx,y+14*dp,ink);
        }
    }
    private void drawWave(Canvas c,float l,float bottom,float span,float height){
        float width=Math.min(span*.50f,166*dp),boxH=Math.min(height*.215f,94*dp);
        if(width<86*dp||boxH<52*dp||height<boxH+95*dp)return;
        float x=l+10*dp,y=bottom-52*dp-boxH;
        ink.setStyle(Paint.Style.FILL);ink.setColor(0xca090c0e);
        c.drawRoundRect(x,y,x+width,y+boxH,6*dp,6*dp,ink);
        float left=x+24*dp,right=x+width-7*dp,top=y+9*dp,base=y+boxH-8*dp;
        ink.setTextAlign(Paint.Align.RIGHT);ink.setTextSize(9*dp);ink.setStrokeWidth(Math.max(1f,.42f*dp));
        for(int i=0;i<5;i++){
            float h=top+(base-top)*i/4;
            ink.setColor((i&1)==0?0x72ffffff:0x34ffffff);
            c.drawLine(left,h,right,h,ink);
            if((i&1)==0){
                ink.setColor(0xffdadddf);
                c.drawText(i==0?"100":i==2?"50":"0",left-3*dp,h+3*dp,ink);
            }
        }
        for(int i=1;i<4;i++){
            float pos=left+(right-left)*i/4;
            ink.setColor(0x24ffffff);c.drawLine(pos,top,pos,base,ink);
        }
        scopeBox.set(left,top,right,base);
        c.drawBitmap(trace,null,scopeBox,filter);
        int zebra=shownOptions&255;
        if(zebra>0&&zebra<=100){
            float z=base-(base-top)*zebra*.01f;
            ink.setColor(0xcaffcf70);ink.setStrokeWidth(Math.max(1f,.75f*dp));
            c.drawLine(left,z,right,z,ink);
        }
    }
    private void drawFocus(Canvas c,int w,int h){
        long age=SystemClock.uptimeMillis()-focusAt;
        if(age>=1100)return;
        float radius=(24+Math.max(0f,1-age/185f)*8)*dp;
        float x=Math.max(radius+dp,Math.min(w-radius-dp,focusX));
        float y=Math.max(radius+dp,Math.min(h-radius-dp,focusY));
        ink.setStyle(Paint.Style.STROKE);ink.setStrokeWidth(1.6f*dp);ink.setColor(0xffffc34b);
        ink.setAlpha(Math.min(255,(int)((1100-age)*255/250)));
        for(int i=-1;i<=1;i+=2)for(int j=-1;j<=1;j+=2){
            float a=x+i*radius,b=y+j*radius;
            c.drawLine(a,b,a-i*9*dp,b,ink);c.drawLine(a,b,a,b-j*9*dp,ink);
        }
        if(age<185||age>=850)postInvalidateOnAnimation();else postInvalidateDelayed(850-age);
    }
    @Override public boolean onTouchEvent(MotionEvent e){
        if(listener==null||frame==null||!isEnabled())return false;
        switch(e.getActionMasked()){
            case MotionEvent.ACTION_DOWN: x0=e.getX();y0=e.getY();tracking=true;break;
            case MotionEvent.ACTION_MOVE:
                if(Math.abs(e.getX()-x0)>slop||Math.abs(e.getY()-y0)>slop)tracking=false;break;
            case MotionEvent.ACTION_UP:if(tracking)performClick();tracking=false;break;
            case MotionEvent.ACTION_CANCEL:
            case MotionEvent.ACTION_POINTER_DOWN:tracking=false;break;
        }
        return true;
    }
    @Override public boolean performClick(){
        super.performClick();
        if(listener==null||frame==null||!transform.invert(inverse))return false;
        focusX=tracking?x0:getWidth()*.5f;focusY=tracking?y0:getHeight()*.5f;
        float[] uv={focusX,focusY};inverse.mapPoints(uv);
        if(uv[0]<0||uv[0]>W||uv[1]<0||uv[1]>H)return false;
        focusAt=SystemClock.uptimeMillis();invalidate();
        listener.focus((128f+uv[0]*(3840f/W))/4096f,(456f+uv[1]*(2160f/H))/3072f);
        return true;
    }
}
