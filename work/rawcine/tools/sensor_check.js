// Compile exactly the ES 3.0 shaders embedded in the application. Keep absolute
// fragment coordinates for the UV plane. Render only a small Y and UV window.
const statusEl=document.getElementById("status");
function assert(ok,s){if(!ok)throw new Error(s)}
function check(){
 const g=document.createElement("canvas").getContext("webgl2",{antialias:false});
 assert(g,"WebGL2 required");
 const W=96,H=48,ww=W*6+16,hh=H*6+4;
 function shader(kind,s){let o=g.createShader(kind);g.shaderSource(o,s);g.compileShader(o);
  assert(g.getShaderParameter(o,g.COMPILE_STATUS),g.getShaderInfoLog(o));return o;}
 const vertex=shader(g.VERTEX_SHADER,'#version 300 es\nvoid main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));gl_Position=vec4(p*2.-1.,0.,1.);}');
 const fb=g.createFramebuffer();g.bindFramebuffer(g.FRAMEBUFFER,fb);
 const tex=g.createTexture();g.bindTexture(g.TEXTURE_2D,tex);
 g.texStorage2D(g.TEXTURE_2D,1,g.RGBA8,W/2,2160+H/2);
 g.framebufferTexture2D(g.FRAMEBUFFER,g.COLOR_ATTACHMENT0,g.TEXTURE_2D,tex,0);
 assert(g.checkFramebufferStatus(g.FRAMEBUFFER)===g.FRAMEBUFFER_COMPLETE,"P010 target");
 const raw=g.createTexture();g.bindTexture(g.TEXTURE_2D,raw);
 g.texStorage2D(g.TEXTURE_2D,1,g.RGBA16UI,ww/4,hh);
 g.texParameteri(g.TEXTURE_2D,g.TEXTURE_MIN_FILTER,g.NEAREST);
 g.texParameteri(g.TEXTURE_2D,g.TEXTURE_MAG_FILTER,g.NEAREST);
 g.disable(g.DITHER);g.disable(g.BLEND);g.enable(g.SCISSOR_TEST);
 g.viewport(0,0,W/2,2160+H/2);
 let count=0;
 function setup(edition,name,pattern){
  const def=data[edition][name],cfa=pattern&3;
  const frag=shader(g.FRAGMENT_SHADER,def.shaders[pattern]);
  let prog=g.createProgram();g.attachShader(prog,vertex);g.attachShader(prog,frag);g.linkProgram(prog);
  assert(g.getProgramParameter(prog,g.LINK_STATUS),g.getProgramInfoLog(prog));g.useProgram(prog);count++;
  const u=n=>g.getUniformLocation(prog,n);
  g.uniform1i(u('raw4'),0);g.uniform2i(u("origin"),8,2);
  const M=def.matrix;
  g.uniformMatrix3fv(u('color'),false,[0,3,6,1,4,7,2,5,8].map(i=>M[i]));
  const yPlane=new Uint16Array(W*H),uvPlane=new Uint16Array(W*H/2);
  function run(make,wb=[1.7,1,1,2.5],bl=[64,69,59,66],inputScale=1){
   g.uniformMatrix3fv(u('color'),false,[0,3,6,1,4,7,2,5,8].map(i=>M[i]*inputScale));
   const buf=new Uint16Array(ww*hh);
   for(let y=0;y<hh;y++)for(let x=0;x<ww;x++){
    const k=(x&1)+2*(y&1),s=k^cfa;
    const f=make(x-8,y-2,s===3?2:s===0?0:1);
    buf[y*ww+x]=Math.round(bl[s]+(1023-bl[s])*Math.min(1,Math.max(0,f/wb[s])));
   }
   g.uniform4fv(u('black'),bl);g.uniform4fv(u('gain'),wb.map((x,i)=>x/(1023-bl[i])));
   if(edition==='new')g.uniform4f(u('head'),1/wb[0],wb[1],wb[2],1/wb[3]);
   g.texSubImage2D(g.TEXTURE_2D,0,0,0,ww/4,hh,g.RGBA_INTEGER,g.UNSIGNED_SHORT,buf);
   for(let [offset,a,n] of [[0,yPlane,H],[pattern>3?360:2160,uvPlane,H/2]]){
    g.scissor(0,offset,W/2,n);g.drawArrays(g.TRIANGLES,0,3);
    g.readPixels(0,offset,W/2,n,g.RGBA,g.UNSIGNED_BYTE,new Uint8Array(a.buffer));
    for(let j=0;j<a.length;j++){if(a[j]&63)throw Error('P010 alignment');a[j]>>=6}
   }
   assert(g.getError()===g.NO_ERROR,'GL error');
   return {Y:yPlane.slice(),C:uvPlane.slice()};
  }
  return {run,close(){g.deleteShader(frag);g.deleteProgram(prog)}};
 }
 const refs={SLOG3:[95,420,598],SLOG2:[90,347,582],VLOG:[128,433,602],LOGC3:[95,400,572],RFLOG:[64,401,659]};
 const result={profiles:0,compiled:0,neutralError:0,grayError:0,highlightChromaError:0,evChecks:0};
 const single=[1,1,1,1],common=[23,23,23,23];
 for(let name of Object.keys(refs)){
  for(let j=0;j<8;j++){
   const {run,close}=setup("new",name,j);
   const marks=run(x=>x<(j>=4?6:1)*32?0:x<(j>=4?6:1)*64?.18:.9,single,common);
   for(let i=0;i<3;i++){
    let y=marks.Y[W*8+16+i*32];
    result.grayError=Math.max(result.grayError,Math.abs(y-refs[name][i]));
    assert(Math.abs(y-refs[name][i])<=1,[name,j,i,y].join(' '));
   }
   const mid=run(()=>.35);
   for(const v of mid.C)result.neutralError=Math.max(result.neutralError,Math.abs(v-512));
   for(const [level,factor] of [[.09,2],[.045,4],[.36,.5],[.72,.25]]){
    const fixed=run(()=>level,single,common,factor);
    assert(Math.abs(fixed.Y[W*8+16]-refs[name][1])<=1,'gray calibration or manual exposure');
    assert(fixed.C.every(v=>Math.abs(v-512)<=1),'exposure changed neutral hue');
    result.evChecks++;
   }
   if(name==="RFLOG"){
    // Non-gray vectors check both the gamut and the BT.2020 NCL matrix.
    const M=data.new.RFLOG.matrix;
    for(const rgb of [[.70,.08,.12],[.10,.60,.03],[.08,.12,.83],[.01,.02,.04]]){
     const shot=run((x,y,c)=>rgb[c],single,common);
     const [r,g,b]=[0,3,6].map(k=>64+120*Math.log2(1+(M[k]*rgb[0]+M[k+1]*rgb[1]+M[k+2]*rgb[2])/.03));
     const y=.2627*r+.678*g+.0593*b;
     const yuv=[y,512+(b-y)/1.8814,512+(r-y)/1.4746].map(Math.round);
     const err=Math.max(...[shot.Y[0],shot.C[0],shot.C[1]].map((v,n)=>Math.abs(v-yuv[n])));
     result.rfColorError=Math.max(result.rfColorError||0,err);
     assert(err<=1,'RF-Log BT.2020 YUV mismatch '+j+' '+err);
    }
   }
   for(const wb of [[1.7,1,1,2.5],[1.7,1,1.08,2.5],[2.33,1.11,1,1.45]]){
    const lamp=run(()=>4,wb);
    for(const v of lamp.C)result.highlightChromaError=Math.max(result.highlightChromaError,Math.abs(v-512));
    assert(Math.max(...lamp.Y)-Math.min(...lamp.Y)<=1,"split green cast");
   }
   assert(result.highlightChromaError===0,'non-neutral full clip '+name+j);
   for(const channel of [0,1,2]){
    let saturated=run((x,y,k)=>k===channel?4:.13),ref=run((x,y,k)=>k===channel?[1.7,1,2.5][channel]:.13);
    assert(saturated.C.every((e,n)=>e===ref.C[n]),'saturation');
    assert(Math.abs(saturated.C[0]-512)+Math.abs(saturated.C[1]-512)>40,'lost LED hue');
   }
   close();
  }
  result.profiles++;
 }
 assert(result.neutralError<=1,"Color plane alignment");
 function chart(which){
  const sample=setup(which,'SLOG3',0),run=sample.run;
  const lamp=run(()=>4);
  const ramp=run(x=>.70+Math.max(x,0)/W*2);
  const Cmax=Math.max(...ramp.C.map(c=>Math.abs(c-512)));
  const Y=ramp.Y.slice(0,W);
  let drop=0;
  for(let x=1;x<W;x++)drop=Math.max(drop,Y[x-1]-Y[x]);
  if(which==='new'){assert(drop<=1,'neutral gradient reversal');assert(Cmax<=2,'purple ramp '+Cmax)}
  const rows=[];
  for(let slope of [0,.18,.45,1]){
   let err=0,tail=0,N=0,edge=0;
   for(const transpose of [false,true])for(const flip of [false,true])for(const phase of [0,1]){
    const distance=(x,y)=>(transpose?(y-22)-(x-44)*slope:(x-44)-(y-22)*slope)-phase;
    const pattern=(x,y)=>((distance(x,y)>=0)!==flip)?.64:.04;
    const out=run(pattern,single,common);
    const lo=run(()=>.04,single,common).Y[0],hi=run(()=>.64,single,common).Y[0];
    for(let y=3;y<H-3;y++)for(let x=3;x<W-3;x++){
     if(Math.abs(distance(x,y))>2)continue;
     const v=out.Y[y*W+x],delta=Math.abs(v-(pattern(x,y)>.1?hi:lo));
     err+=delta;N++;edge=Math.max(edge,delta);tail=Math.max(tail,lo-v,v-hi);
    }
   }
   assert(tail<=1,'edge overshoot '+tail);
   rows.push({slope,MAE:+(err/N).toFixed(3),overshoot:tail,maximum:edge,n:N});
  }
  sample.close();return {lamp:[lamp.Y[0],lamp.C[0],lamp.C[1]],maxRampChroma:Cmax,drop,rows};
 }
 result.current=chart('new');
 if(data.old){
  result.previous=chart('old');
  assert(result.current.rows[0].MAE<result.previous.rows[0].MAE,'straight step regression');
 }
 result.compiled=count;
 return result;
}
try{window.report=check();statusEl.textContent=JSON.stringify(report,null,2)}
catch(e){window.failure=String(e)+' '+e.stack;statusEl.textContent=failure}
