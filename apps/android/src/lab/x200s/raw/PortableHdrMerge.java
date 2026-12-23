package lab.x200s.raw;

import java.io.IOException;
import java.nio.*;

/** Three calibrated, mapped Bayer planes. The central exposure stays on its native
 * lattice. No rescaling, sharpening or JPEG tone curve enters the linear file. */
final class PortableHdrMerge {
    private static final int BLOCK=24;
    interface Guard { void check()throws IOException; }

    static final class Frame {
        final ByteBuffer plane;
        final ShortBuffer pixels;
        final float[] black,scale=new float[4];
        final long stamp,time;
        final int iso,white;
        float relative=1f;
        int dx,dy;
        float error;
        Frame(ByteBuffer data,float[] black,int white,long stamp,long time,int iso)throws IOException{
            if(time<=0||iso<=0||stamp<=0)throw new IOException("缺少 HDR 实拍曝光或时间戳");
            PackedBayer.checkLevels(16,white,black);
            plane=data.slice().order(ByteOrder.LITTLE_ENDIAN);
            pixels=plane.asShortBuffer();this.white=white;
            this.stamp=stamp;this.time=time;this.iso=iso;this.black=black.clone();
            for(int i=0;i<4;i++)scale[i]=1f/(white-black[i]);
        }
        void verify(Frame ref,int lane)throws IOException{
            if(stamp<=ref.stamp||Math.abs(ShiftBracket.stops(iso/(double)ref.iso))>.10)
                throw new IOException("HDR 时间戳或固定 ISO 不符");
            double ratio=(ref.time*(double)ref.iso)/(time*(double)iso);
            if(lane<1||lane>2||Math.abs(ShiftBracket.stops(ratio)+ShiftBracket.EV[lane])>.21)
                throw new IOException("实际曝光未达到 ±1 EV");
            relative=(float)ratio;
        }
        float value(int i,int site){
            return ((pixels.get(i)&65535)-black[site])*scale[site];
        }
    }

    private final int w,h,cfa;
    private final Frame[] frames;
    private final float[] wb,matrix;
    private final float[][] mosaic;
    private final short[][] rows;
    private final float[] ref=new float[4],dark=new float[4],light=new float[4],hit=new float[4];
    final int[] accepted=new int[3];

    PortableHdrMerge(int w,int h,int cfa,Frame[] frames,float[] gains,float[] ccm)throws IOException{
        if(w<32||h<32||w>65535||h>65535||((w|h)&1)!=0||(long)w*h>26_000_000L||cfa<0||cfa>3||
           frames==null||frames.length!=3||gains==null||gains.length!=4||ccm==null||ccm.length!=9)
            throw new IOException("HDR 参数无效");
        this.w=w;this.h=h;this.cfa=cfa;this.frames=frames;
        wb=gains.clone();matrix=ccm.clone();
        for(float g:wb)if(!(g>0&&g<=64))throw new IOException("白平衡无效");
        if(!RawColor.normalize(matrix))throw new IOException("颜色矩阵无效");
        for(int k=0;k<3;k++){
            Frame f=frames[k];
            if(f==null||f.pixels.remaining()!=(long)w*h||k>0&&f.stamp<=frames[k-1].stamp)
                throw new IOException("三张 HDR 原片不完整或乱序");
            if(k>0)f.verify(frames[0],k);
        }
        rows=new short[3][2*w];
        mosaic=new float[6][w];
    }

    // Sparse green samples in the exposure interval measurable in both images.
    // Use an even displacement to keep each individual Bayer phase intact.
    private void align(Frame f)throws IOException{
        int radius=Math.min(64,Math.min(w,h)/12)&~3;
        int margin=radius+2,step=Math.max(2,(int)(Math.sqrt(w*(double)h/3000.))&~1);
        int[] index=new int[(1+w/step)*(1+h/step)];
        float[] values=new float[index.length];
        int g=cfa^1,n=0;
        float cap=.97f*Math.min(1f,f.relative);
        int seed=0;
        for(int y=margin+g/2;y<h-margin;y+=step)for(int x=margin+(g&1);x<w-margin;x+=step){
            // Dither samples within each cell to avoid a phase lock to repeating textures.
            seed=1664525*seed+1013904223;
            int sx=Math.min(w-margin-1,x+2*((seed>>>16)%(step/2)));
            int sy=Math.min(h-margin-1,y+2*((seed&65535)%(step/2)));
            int i=(sy-((sy-y)&1))*w+sx-((sx-x)&1);
            float v=frames[0].value(i,g);
            if(v>.012f&&v<cap){index[n]=i;values[n++]=v;}
        }
        if(n<32)throw new IOException("可配准细节不足，请避开大面积过曝或极暗场景");
        int dx=0,dy=0;
        float best=Float.MAX_VALUE;
        // Search every Bayer displacement on a sparse subset, then verify a
        // neighborhood against the complete grid. Skipping every other phase
        // of the search itself would lose thin, high-frequency textures.
        for(int pass=0;pass<2;pass++){
            best=Float.MAX_VALUE;
            int range=pass==0?radius:4;
            int stride=pass==0?Math.max(1,n/720):1;
            int x0=dx,y0=dy;
            for(int y=Math.max(-radius,y0-range);y<=Math.min(radius,y0+range);y+=2){
                for(int x=Math.max(-radius,x0-range);x<=Math.min(radius,x0+range);x+=2){
                    int offset=y*w+x;
                    float sum=0;
                    for(int i=0;i<n;i+=stride){
                        float v=values[i],alt=Math.min(cap,f.value(index[i]+offset,g)*f.relative);
                        sum+=Math.min(.4f,Math.abs(v-alt)/(.06f+v));
                    }
                    float cost=sum/((n+stride-1)/stride)+.00008f*(Math.abs(x)+Math.abs(y));
                    if(cost<best){best=cost;dx=x;dy=y;}
                }
            }
        }
        if(best>.16f)throw new IOException("HDR 配准失败，请保持取景稳定");
        f.dx=dx;f.dy=dy;f.error=best;
    }

    private static float smooth(float x){
        return x<=0?0:x>=1?1:x*x*(3-2*x);
    }
    private float sample(int lane,int x,float[] out){
        Frame f=frames[lane];
        short[] src=rows[lane];
        float peak=0;
        for(int i=0;i<4;i++){
            int at=x+f.dx+(i&1)+(i>>1)*w;
            float v=Math.max(0f,((src[at]&65535)-f.black[i])*f.scale[i]);
            out[i]=v*f.relative;
            peak=Math.max(peak,v);
        }
        return peak;
    }
    // A moving edge must not donate chroma to a clipped highlight. Evaluate all
    // four sites with a common ceiling before committing to one weight per cell.
    private float trust(int lane,int x,int y,float[] alt){
        Frame f=frames[lane];
        if(x+f.dx<0||x+f.dx>=w||y+f.dy<0||y+f.dy>=h)return 0;
        sample(lane,x,alt);
        float diff=0,ceiling=.965f*Math.min(1f,f.relative);
        for(int i=0;i<4;i++){
            float a=Math.min(ceiling,ref[i]),b=Math.min(ceiling,alt[i]);
            diff=Math.max(diff,Math.abs(a-b)/(.022f+.24f*Math.max(a,b)));
        }
        float weight=1f-smooth((diff-.35f)*1.4f);
        if(weight>.5f)accepted[lane]++;
        return weight;
    }
    private void pair(int y){
        for(int lane=0;lane<3;lane++){
            Frame f=frames[lane];
            int source=y+f.dy;
            if(source>=0&&source<h){
                f.pixels.position(source*w);
                f.pixels.get(rows[lane]);
            }
        }
        float[] top=mosaic[y%6],bottom=mosaic[(y+1)%6];
        for(int x=0;x<w;x+=2){
            float peak=sample(0,x,ref);
            float shorter=trust(1,x,y,dark),longer=trust(2,x,y,light);
            float ws=shorter*(.06f+.94f*smooth((peak-.74f)/.22f));
            float wl=longer*.64f*(1f-smooth((peak-.19f)/.26f));
            float max=0;
            for(int i=0;i<4;i++){
                float r=ref[i];
                float frac=shorter>.75f?dark[i]/frames[1].relative:r;
                hit[i]=smooth((frac-.963f)/.035f);
                ref[i]=(r+ws*(dark[i]-r)+wl*(light[i]-r))*wb[i];
                max=Math.max(max,ref[i]);
            }
            // Only lift missing neutral highlights. A colored light with an
            // unsaturated weak channel must retain its actual chroma.
            if(max>0&&hit[0]+hit[1]+hit[2]+hit[3]>0){
                float neutral=1f;
                for(int i=0;i<4;i++)
                    neutral=Math.min(neutral,hit[i]+(1f-hit[i])*smooth((ref[i]/max-.65f)/.27f));
                for(int i=0;i<4;i++)ref[i]+=neutral*hit[i]*(max-ref[i]);
            }
            top[x]=ref[0];top[x+1]=ref[1];bottom[x]=ref[2];bottom[x+1]=ref[3];
        }
    }
    private static short linear(float value){
        return (short)Math.min(65535,Math.max(0,(int)(value*8192f+.5f)));
    }
    private void demosaic(int y,short[] rgb,int at){
        float[] above=mosaic[(y==0?1:y-1)%6],row=mosaic[y%6],below=mosaic[(y==h-1?y-1:y+1)%6];
        for(int x=0;x<w;x++){
            int l=x==0?1:x-1,r=x==w-1?w-2:x+1;
            int phase=(((y&1)<<1)|(x&1))^cfa;
            float red,green,blue;
            float horizontal=.5f*(row[l]+row[r]),vertical=.5f*(above[x]+below[x]);
            if(phase==0||phase==3){
                float diagonal=.25f*(above[l]+above[r]+below[l]+below[r]);
                red=phase==0?row[x]:diagonal;blue=phase==3?row[x]:diagonal;
                green=.5f*(horizontal+vertical);
            }else{
                green=row[x];red=phase==1?horizontal:vertical;blue=phase==1?vertical:horizontal;
            }
            for(int i=0;i<3;i++)rgb[at++]=linear(matrix[i]*red+matrix[i+3]*green+matrix[i+6]*blue);
        }
    }
    void render(ShiftDng dng,Preview preview,Guard guard)throws IOException{
        guard.check();align(frames[1]);guard.check();align(frames[2]);
        short[] rgb=new short[3*w*BLOCK];
        ByteBuffer block=ByteBuffer.allocateDirect(6*w*BLOCK).order(ByteOrder.LITTLE_ENDIAN);
        ShortBuffer words=block.asShortBuffer();
        pair(0);
        for(int first=0;first<h;first+=BLOCK){
            guard.check();
            int count=Math.min(BLOCK,h-first);
            for(int y=first;y<first+count;y+=2){
                if(y+2<h)pair(y+2);
                int pos=(y-first)*3*w;
                demosaic(y,rgb,pos);demosaic(y+1,rgb,pos+3*w);
            }
            words.clear();words.put(rgb,0,count*3*w);
            dng.write(first,count,block);
            if(preview!=null)preview.add(first,count,rgb);
        }
        accepted[0]=w*h/4;
        if(Math.min(accepted[1],accepted[2])<accepted[0]/5)
            throw new IOException("移动区域过大，三档曝光不一致");
    }

    /** Display-only SDR rendering. Three-exposure HDR retains its bounded preview.
     * A super-resolution JPEG always has the DNG's dimensions. There is no
     * intermediate bitmap and no downsampling of the luminance plane. */
    static final class Preview {
        final byte[] nv21;
        final int width,height;
        private final int source,step;
        private final int[] tone=new int[65536];
        private final boolean[] written;
        volatile String failure;

        static int sampleStep(int w,int h){
            return (long)w*h>14_000_000L?2:1;
        }
        Preview(int w,int h){
            this(w,h,3,false);
        }
        private Preview(int w,int h,int baseline,boolean shift){
            source=w;
            step=shift?1:sampleStep(w,h);
            width=(w/step)&~1;height=(h/step)&~1;
            written=shift?new boolean[height/2]:null;
            nv21=new byte[width*height*3/2];
            for(int i=0;i<tone.length;i++){
                double v=i/(double)(65536>>baseline);
                double x=v<=.5?1.5*v/(1+2*v/3):1-.4375/(1+27*(v-.5)/14);
                tone[i]=(int)(255*(x<=.0031308?12.92*x:1.055*Math.pow(x,1/2.4)-.055)+.5);
            }
        }
        // Only for a dedicated still recovered from its RGB16 output. Unlike portable
        // JPEGs the original pipeline uses Rec.709, not sRGB, and two distinct knees.
        void dedicatedTone(int baseline, boolean hdr) {
            for (int i = 0; i < tone.length; i++) {
                double scene = i / (double)(65536 >> baseline);
                tone[i] = (int)Math.round(255 * RawColor.standard709(scene, hdr));
            }
        }
        // Input dimensions are the Bayer mosaic. One output NV21 allocation
        // takes 6 bytes per input site. Leave room for registration, at least
        // one wide fusion stripe, the DNG writer and the Android JPEG encoder.
        static Preview shift(int w,int h,int baseline,long spare){
            if(w<1||h<1||w>32767||h>32767||(long)w*h>26_000_000L||baseline<3||baseline>5)
                throw new IllegalArgumentException("超分 JPEG 参数无效");
            long reserve=Math.max(56L<<20,3072L*w);
            if(spare<reserve+6L*w*h)return null;
            try{return new Preview(w*2,h*2,baseline,true);}
            catch(OutOfMemoryError unavailable){return null;}
        }
        boolean complete(){
            if(written==null||failure!=null)return false;
            for(boolean pair:written)if(!pair)return false;
            return true;
        }
        private int channel(short[] rgb,int p){
            int value=rgb[p]&65535;
            if(step==2){
                // Average in linear light before the display curve. Do not
                // decimate onto a single Bayer phase on high-res sensors.
                int q=p+3*source;
                value=(value+(rgb[p+3]&65535)+(rgb[q]&65535)+(rgb[q+3]&65535)+2)/4;
            }
            return tone[value];
        }
        private static byte code(float v){return (byte)Math.max(0,Math.min(255,(int)(v+.5f)));}
        // Native RGB16 stripes have the same little-endian layout as ShiftDng.
        // Copy just two scanlines at once; leave the writer's buffer untouched.
        void add(int first,int count,ByteBuffer rgb){
            if(failure!=null)return;
            if(rgb==null||rgb.limit()<6L*width*count||!valid(first,count)){
                failure="超分 JPEG 条带无效";return;
            }
            try{
                ByteBuffer view=rgb.duplicate();
                view.position(0);
                ShortBuffer in=view.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer();
                short[] pair=new short[6*width];
                for(int i=0;i<count;i+=2){
                    in.get(pair);
                    convert(first+i,2,pair);
                }
            }catch(OutOfMemoryError e){failure="内存不足";}
            catch(RuntimeException e){failure="超分 JPEG 转换失败";}
        }
        private boolean valid(int first,int count){
            return written!=null&&((first|count)&1)==0&&first>=0&&count>0&&count<=height-first;
        }
        void add(int first,int count,short[] rgb){
            if(written!=null&&(rgb==null||rgb.length<3L*width*count||!valid(first,count))){
                failure="超分 JPEG 条带无效";return;
            }
            convert(first,count,rgb);
        }
        private void convert(int first,int count,short[] rgb){
            for(int y=first/step;y<height&&y*step<first+count;y+=2)for(int x=0;x<width;x+=2){
                float red=0,blue=0,sum=0;
                for(int j=0;j<2;j++)for(int i=0;i<2;i++){
                    int pos=3*(((y+j)*step-first)*source+(x+i)*step);
                    int r=channel(rgb,pos),g=channel(rgb,pos+1),b=channel(rgb,pos+2);
                    float luma=.299f*r+.587f*g+.114f*b;
                    nv21[(y+j)*width+x+i]=code(luma);
                    sum+=luma;red+=r;blue+=b;
                }
                int uv=width*height+y/2*width+x;
                nv21[uv]=code(128+.17831669f*(red-sum));
                nv21[uv+1]=code(128+.14108352f*(blue-sum));
            }
            // ShiftDng.write has already claimed disjoint output rows. The
            // publishing thread verifies completeness after joining workers.
            if(written!=null)for(int y=first;y<first+count;y+=2)written[y/2]=true;
        }
    }
}
