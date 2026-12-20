package lab.x200s.duet;
import java.nio.*;import java.io.*;import java.lang.reflect.*;
public class Run {
 public static void main(String[] args)throws Exception{
  Align a=new Align();
  DataInputStream d=new DataInputStream(System.in);
  DataOutputStream o=new DataOutputStream(System.out);
  ByteBuffer input=ByteBuffer.allocateDirect(384*216*4);
  ByteBuffer output=ByteBuffer.allocateDirect(24*14*4);
  byte[] pix=new byte[input.capacity()],buf=new byte[output.capacity()];
  int it=0;
  while(true){
   try{d.readFully(pix);}catch(EOFException e){break;}
   input.clear();input.put(pix);input.flip();
   long start=System.nanoTime();
   a.estimate(input,output);
   long dur=System.nanoTime()-start;
   output.get(buf);o.write(buf);o.flush();
   System.err.printf("frame%d %.1fms conf=%.3f",it++,dur/1e6,a.meanConfidence);
   for(String n:new String[]{"tx","ty","scale","rot","global"})System.err.printf(" %s=%.3f",n,Align.class.getDeclaredField(n).trySetAccessible()?get(a,n):Float.NaN);
   System.err.println();
  }
  if(it>0){for(int i=0;i<50;i++)a.estimate(input,output);long t=System.nanoTime();for(int i=0;i<100;i++)a.estimate(input,output);System.err.printf("time %.3fms%n",(System.nanoTime()-t)/1e8);}
 }
 private static float get(Align a,String n)throws Exception{Field f=Align.class.getDeclaredField(n);f.setAccessible(true);return f.getFloat(a);}
}
