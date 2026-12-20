#include "camera_core.hpp"
#include <iostream>
#include <iomanip>
#include <string>

int main(int argc,char** argv) {
    using namespace xcam;
    try {
        const Noise profile{.0001,.000002};
        const Config c{.0001,.1};
        Scene s{.004,.85,.005,false,0.,0.,false,profile};
        std::cout<<std::fixed<<std::setprecision(4);
        auto print=[&](const char* title){
            auto p=planBurst(s,c);
            std::cout<<title<<": ";
            if(p.retrySec>0) {std::cout<<"re-probe at "<<1000*p.retrySec<<" ms\n";return;}
            std::cout<<p.shortCount<<" x "<<1000*p.shortSec<<" ms";
            if(p.longSec>0) std::cout<<" + 1 x "<<p.longSec*1000<<" ms (static regions only)";
            std::cout<<" | SNR estimate short-only "<<p.shortOnlySNR
                     <<", static "<<p.staticSNR<<" | goal "<<(p.targetMet?"met":"unmet");
            if(p.minTimeBinds) std::cout<<" | limited by minimum exposure";
            if(p.clippedAtMinimum) std::cout<<" | highlight clip unavoidable at this gain";
            std::cout<<'\n';
        };
        if(argc==7){
            const auto arg=[&](int i){
                std::string token=argv[i]; std::size_t last=0;
                double value=std::stod(token,&last);
                check(last==token.size() && std::isfinite(value),"numbers only");
                return value;
            };
            s.probeSec=arg(1)/1000.; s.highlight=arg(2); s.shadow=arg(3);
            s.subjectPxSec=arg(4); s.backgroundPxSec=arg(5);
            check(arg(6)==0 || arg(6)==1,"motion flag must be 0 or 1");
            s.widespreadMotion=arg(6)==1;
            print("Custom (illustrative noise profile)");
        }else if(argc==1){
            print("Static");
            s.subjectPxSec=400;
            print("Moving subject");
            s.widespreadMotion=true;
            print("Widespread motion");
            s.clipped=true;
            print("Clipped");
        }else{
            std::cerr<<"Usage: example [probe_ms highlight shadow subject_px_s background_px_s widespread_0_or_1]\n";
            return 2;
        }
        for(double fps:{24.,25.,50.}){
            const double angle=fps==24.?172.8:180.;
            std::cout<<fps<<"p, "<<angle<<" deg -> "<<1000*shutterSeconds(fps,angle)
                     <<" ms; duration multiplier in 25p = "<<slowFactor(fps,25.)<<'\n';
        }
        std::cout<<"A -> B, 2 s; native focus units every 0.5 s:";
        for(int i=0;i<=4;i++) std::cout<<' '<<pullFocus(2.,.5,i*.5,2.);
        std::cout<<'\n';
        return 0;
    }catch(const std::exception& e){std::cerr<<"Invalid input: "<<e.what()<<'\n'; return 2;}
}
