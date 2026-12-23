#include "camera_core.hpp"
#include <iostream>
#include <limits>

int main(){
    using namespace xcam;
    int n=0, failures=0;
    auto test=[&](bool ok, const char* msg){
        ++n;
        if (!ok) { ++failures; std::cerr<<"FAIL: "<<msg<<'\n'; }
    };
    auto eq=[](double a, double b){return std::abs(a-b)<1e-10;};
    const Noise noise{1e-4,2e-6};
    const Config c{.0001,.1};
    const Scene base{.004,.85,.005,false,0,0,false,noise};
    const auto p=planBurst(base,c);
    test(eq(p.shortSec,.004) && p.shortCount==3,"static shorts");
    test(eq(p.longSec,.016) && p.targetMet,"static long");
    test(eq(p.staticSNR,std::sqrt(130.)),"variance estimate");
    test(eq(p.shortOnlySNR,std::sqrt(30.)),"short-only SNR");
    auto s=base;
    s.clipped=true;
    auto a=planBurst(s,c);
    test(eq(a.retrySec,.001) && a.shortCount==0,"clipped probe");
    s.probeSec=.0002;
    test(eq(planBurst(s,c).retrySec,c.minSec),"bound retry");
    s.probeSec=c.minSec;
    a=planBurst(s,c);
    test(a.clippedAtMinimum && !a.targetMet && a.shortCount==1 && a.retrySec==0,"no retry loop");
    s=base; s.subjectPxSec=400;
    a=planBurst(s,c);
    test(eq(a.shortSec,.002),"motion limit");
    test(eq(a.longSec,.016),"stable background");
    s.widespreadMotion=true;
    a=planBurst(s,c);
    test(a.longSec==0 && a.shortCount==6 && !a.targetMet,"no long in global motion");
    s=base; s.backgroundPxSec=150;
    test(planBurst(s,c).longSec==0,"background motion limit");
    s=base; s.subjectPxSec=20000;
    test(planBurst(s,c).minTimeBinds,"hardware lower bound");
    s=base; s.shadow=.08;
    test(planBurst(s,c).shortCount==1,"skip unnecessary HDR");
    s=base; s.shadow=0;
    test(!planBurst(s,c).targetMet,"black shadow estimate unavailable");
    s=base; s.highlight=.425;
    test(eq(planBurst(s,c).shortSec,.008),"unclipped scaling");
    s=base; s.highlight=.99;
    test(planBurst(s,c).retrySec>0,"conservative clip threshold");
    s=base; s.highlight=std::numeric_limits<double>::quiet_NaN();
    try { planBurst(s,c); test(false,"NaN"); }
    catch(const std::invalid_argument&) {test(true,"NaN");}
    const Sample ref{.005,.004,noise,1.};
    auto f=fuse(ref,{{.020,.016,noise,1.}});
    test(f.valid && f.used==2 && eq(f.value,.005),"exposure normalization");
    f=fuse(ref,{{.0205,.016,noise,1.},{.98,.016,noise,1.},
                {.11,.016,noise,1.},{.02,.016,noise,0.}});
    test(f.used==2 && f.value>.005 && f.value<.005125,"motion, clipping, visibility masks");
    f=fuse(ref,{{.0185,.0148,noise,1.}});
    test(f.used==2 && eq(f.value,.005),"actual non-integer exposure ratio");
    test(!fuse({1.,.004,noise,1.},{}).valid,"saturated reference");
    test(fuse(ref,{{.5,.016,noise,1.}}).used==1,"ghost rejection");
    test(fuse(ref,{{.019,.016,noise,0.}}).used==1,"occlusion mask");
    for(double v:{0.,10.,50.,100.,200.,400.,1200.}) {
        s=base; s.backgroundPxSec=v;
        a=planBurst(s,c);
        test(a.shortSec*v<=c.blurBudgetPx+1e-10 && a.longSec*v<=c.blurBudgetPx+1e-10,
             "background blur never exceeds budget");
    }
    std::cout<<n<<" checks, "<<failures<<" failures\n";
    return failures?1:0;
}
