package lab.x200s.raw;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Host test, use tools/host/check_shift_dng.py to run in an empty scratch
 * directory and check the generated RGB16 data with independent decoders. */
public final class ShiftDngTest {
    private static final int W=8192,H=6144;
    private static final int[] LEVELS={0,1,1475,8192,8193,16384,32768,49152,65534,65535};
    private static final long TIME=1600000000123L;
    private interface Operation {void run()throws IOException;}
    private static void require(boolean ok,String why){if(!ok)throw new AssertionError(why);}
    private static void rejected(Operation op)throws IOException{
        try{op.run();}catch(IOException expected){return;}
        throw new AssertionError("invalid operation accepted");
    }
    private static ShiftDng small(File dir,String name)throws IOException{
        return new ShiftDng(dir,name,128,96,1,"2",8,false,TIME,20_000_000L,125);
    }
    private static void lifecycle(File dir)throws IOException{
        String name="test.dng";
        File dest=new File(dir,name);
        ByteBuffer data=ByteBuffer.allocateDirect(128*96*6);
        rejected(()->small(dir,"../unsafe.dng"));
        rejected(()->new ShiftDng(dir,name,65535,65535,1,"2",1,false,TIME,0,0));
        rejected(()->new ShiftDng(dir,name,128,96,9,"2",1,false,TIME,0,0));
        try(ShiftDng d=small(dir,name)){
            rejected(()->d.write(-1,1,data));rejected(()->d.write(0,0,data));
            rejected(()->d.write(95,2,data));rejected(()->d.write(0,Integer.MAX_VALUE,data));
            rejected(()->d.write(0,1,ByteBuffer.allocateDirect(128*6-1)));
            rejected(()->d.write(0,1,ByteBuffer.allocate(128*6)));
            d.write(95,1,data);
            rejected(()->d.write(94,2,data));rejected(()->d.write(95,1,data));
            rejected(d::finish); // last row alone gives the correct length
            require(!dest.exists(),"incomplete result visible");
        }
        require(dir.list().length==0,"partial left behind");
        try(ShiftDng d=small(dir,name)){
            d.write(0,96,data);
            File[] partial=dir.listFiles();require(partial.length==1,"unexpected directory");
            try(RandomAccessFile f=new RandomAccessFile(partial[0],"rw")){f.setLength(4096);}
            rejected(d::finish);
        }
        try(ShiftDng d=small(dir,name)){
            d.write(0,96,data);
            Files.write(dest.toPath(),new byte[]{7,3,1},java.nio.file.StandardOpenOption.CREATE_NEW);
            rejected(d::finish);
        }
        rejected(()->small(dir,name));
        require(Arrays.equals(Files.readAllBytes(dest.toPath()),new byte[]{7,3,1}),"existing target overwritten");
        Files.delete(dest.toPath());
        try(ShiftDng d=small(dir,"main.dng")){
            d.write(0,96,data.asReadOnlyBuffer());
            File result=d.finish();
            require(result.equals(d.finish()),"finish not idempotent");
            rejected(()->d.write(0,1,data));
        }
        require(new File(dir,"main.dng").isFile(),"completed file removed");
    }
    private static void stripe(ShiftDng writer,int worker)throws IOException{
        ByteBuffer data=ByteBuffer.allocateDirect(W*128*6).order(ByteOrder.LITTLE_ENDIAN);
        ShortBuffer rgb=data.asShortBuffer();
        // Across all workers every stripe is issued once. The first scheduled
        // stripe touches the final row, exercising sparse positional writes.
        for(int i=worker;i<48;i+=3){
            int y0=((47+i*17)%48)*128;
            rgb.clear();
            for(int y=y0;y<y0+128;y++)for(int x=0;x<W;x++){
                if(x<LEVELS.length){
                    short code=(short)LEVELS[x];
                    rgb.put(code).put(code).put(code);
                }else{
                    rgb.put((short)(x*3+y*5)).put((short)(x*7+y*11)).put((short)(x*17+y*13));
                }
            }
            writer.write(y0,128,data);
            require(data.position()==0&&data.limit()==W*128*6,"caller buffer mutated");
        }
    }
    /** Identical scene values across baselines, with asymmetric corners for orientation tests. */
    private static void chart(File dir, int baseline, int orientation) throws IOException {
        int width = 768, height = 512;
        double[][] patches = {
            {.5, .04, .04}, {.04, .5, .04}, {.04, .04, .5}, {.18, .18, .18},
            {0, 0, 0}, {.0625, .0625, .0625}, {.25, .25, .25}, {.5, .5, .5},
            {1, 1, 1}, {2, 2, 2}, {4, 4, 4}, {7.5, 7.5, 7.5},
            {.04, .5, .5}, {.5, .04, .5}, {.5, .5, .04}, {.125, .125, .125}
        };
        String name = String.format(Locale.ROOT, "linear-b%d-o%d.dng", baseline, orientation);
        ByteBuffer stripe = ByteBuffer.allocateDirect(width * 128 * 6).order(ByteOrder.LITTLE_ENDIAN);
        try (ShiftDng writer = new ShiftDng(dir, name, width, height, orientation, "", 48, true,
                TIME, 8_000_000L, 200, "RawFrame", "Synthetic", baseline)) {
            for (int band = 0; band < 4; band++) {
                stripe.clear();
                for (int y = 0; y < 128; y++) {
                    for (int x = 0; x < width; x++) {
                        double[] patch = patches[4 * band + x / (width / 4)];
                        for (double value : patch) stripe.putShort((short)Math.round(value * (65536 >> baseline)));
                    }
                }
                stripe.flip();
                writer.write(band * 128, 128, stripe);
            }
            writer.finish();
        }
    }

    public static void main(String[] args)throws Exception{
        File dir=new File(args[0]);
        require(dir.isDirectory()&&dir.list().length==0,"empty scratch folder required");
        if (args.length == 2 && "--charts".equals(args[1])) {
            for (int baseline = 3; baseline <= 5; baseline++) chart(dir, baseline, 1);
            for (int orientation : new int[]{3, 6, 8}) chart(dir, 3, orientation);
            return;
        }
        lifecycle(dir);
        File dest=new File(dir,"tele.dng");
        try(ShiftDng writer=new ShiftDng(dir,dest.getName(),W,H,6,"3",16,true,TIME,16_666_667L,400)){
            ExecutorService pool=Executors.newFixedThreadPool(3);
            try{
                Future<?>[] pending=new Future<?>[3];
                for(int i=0;i<3;i++){
                    final int worker=i;
                    pending[i]=pool.submit(()->{stripe(writer,worker);return null;});
                }
                for(Future<?> job:pending)job.get();
            }finally{pool.shutdown();pool.awaitTermination(30,TimeUnit.SECONDS);}
            require(!dest.exists()&&writer.finish().equals(dest),"publication");
        }
        require(dest.length()==ShiftDng.HEADER+6L*W*H&&dir.list().length==2,"file size or partial");
        System.out.println("ShiftDng lifecycle, bounds, overlap, truncation, collision and 3-worker output passed.");
    }
}
