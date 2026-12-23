"""Build an offline WebGL2 regression page from the actual Java GLSL generator.

Run python check_sensor.py path/to/check.html [--baseline path/to/1.5.1/SLog3.java]
Open the page in a WebGL2 browser. Uses JDK17. No phone, test photos or network.
"""
from pathlib import Path
import argparse, subprocess, tempfile, os, json
base=Path(__file__).resolve().parent
src=base.parent/'src/lab/x200s/raw'

def generate(path, tmp):
    text=path.read_text(encoding="utf-8")
    source="package lab.x200s.raw;\n"+text[text.index("final class SLog3 {"):text.index("    static final double[] CINE=")]+"}\n"
    (tmp/'SLog3.java').write_text(source,encoding='utf-8')
    (tmp/'Show.java').write_text("""
package lab.x200s.raw;
import java.nio.file.*;
public class Show {
 public static void main(String[] args)throws Exception{
  for(LogProfile p:LogProfile.values()){
   SLog3 shader=new SLog3(p);
   for(int i=0;i<8;i++)Files.writeString(Path.of(p.name()+i+".glsl"),shader.shader(i>3,i%4));
   Files.writeString(Path.of(p.name()+".json"),java.util.Arrays.toString(p.matrix));
  }
 }
}""", encoding='utf-8')
    jdk=Path(os.environ.get("JAVA_HOME") or base.parent.parent/"sdk/jdk/jdk-17.0.21.1+2")
    def exe(n):
        f=jdk/'bin'/(n+'.exe' if os.name=='nt' else n)
        return str(f) if f.exists() else n
    subprocess.run([exe('javac'),'-encoding','UTF-8','-d','.',str(src/'LogProfile.java'),'SLog3.java','Show.java'],cwd=tmp,check=True)
    subprocess.run([exe('java'),'-cp','.','lab.x200s.raw.Show'],cwd=tmp,check=True)
    return {p.stem:dict(matrix=json.loads(p.read_text()),shaders=[(tmp/f'{p.stem}{i}.glsl').read_text() for i in range(8)]) for p in tmp.glob('*.json')}

if __name__=="__main__":
    arg=argparse.ArgumentParser()
    arg.add_argument('page',type=Path)
    arg.add_argument('--baseline',type=Path)
    a=arg.parse_args()
    with tempfile.TemporaryDirectory() as td:
        data={'new':generate(src/'SLog3.java',Path(td))}
        if a.baseline:data['old']=generate(a.baseline,Path(td))
    a.page.write_text('<!doctype html><meta charset=utf-8><title>RAW sensor checks</title><pre id="status"></pre><script>const data='+json.dumps(data)+';\n'+(base/'sensor_check.js').read_text('utf-8')+'\n</script>',encoding='utf-8')
