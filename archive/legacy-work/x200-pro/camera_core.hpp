#pragma once

// Host-side reference algorithms for a Camera2 camera. No Android dependencies.
// All times are seconds. Use the same sensor mode, aperture and gain throughout a burst.
#include <algorithm>
#include <cmath>
#include <cstddef>
#include <stdexcept>
#include <vector>

namespace xcam {

inline void check(bool ok, const char* error) {
    if (!ok) throw std::invalid_argument(error);
}
inline bool positive(double n) { return std::isfinite(n) && n > 0; }
inline bool nonnegative(double n) { return std::isfinite(n) && n >= 0; }

// captureFps is the acquisition rate. Never substitute the project timebase.
inline double shutterSeconds(double captureFps, double angle) {
    check(positive(captureFps) && positive(angle) && angle <= 360, "fps / angle");
    return (angle / 360.) / captureFps;
}
inline double angleDegrees(double captureFps, double seconds) {
    check(positive(captureFps) && positive(seconds), "fps / exposure");
    return 360. * captureFps * seconds;
}
inline double slowFactor(double captureFps, double projectFps) {
    check(positive(captureFps) && positive(projectFps), "fps / timebase");
    return captureFps / projectFps;
}
// Native lens units, usually diopters. Zero speed and acceleration at each end.
inline double pullFocus(double a, double b, double elapsedSec, double durationSec) {
    check(nonnegative(a) && nonnegative(b) && positive(durationSec)
          && std::isfinite(elapsedSec), "focus / duration");
    double u = std::clamp(elapsedSec / durationSec, 0., 1.);
    double s = std::clamp(u*u*u * (10. + u * (6.*u - 15.)), 0., 1.);
    return (1.-s)*a + s*b;
}

// Per-CFA-channel coefficients for normalized, black-subtracted linear samples.
struct Noise {
    double shot, readVariance;
    double variance(double x) const {
        check(nonnegative(shot) && nonnegative(readVariance)
              && (shot>0 || readVariance>0) && std::isfinite(x), "noise profile");
        return std::max(1e-15, shot*std::max(x,0.) + readVariance);
    }
};

struct Scene {
    double probeSec;            // Actual exposure from CaptureResult
    double highlight;           // Max of per-channel P99.8 in protected ROI, [0,1]
    double shadow;              // Median in an important shadow ROI, linear
    bool clipped;               // Protected detail already clipped in probe
    double subjectPxSec;        // Residual motion at output scale, including camera shake
    double backgroundPxSec;
    bool widespreadMotion;      // Unreliable global alignment / large moving areas
    Noise noise;                // Representative shadow channel, at the fixed gain
};
struct Config {
    double minSec, maxSec;      // Effective range of this physical camera and mode
    double highlightTarget = .85;
    double blurBudgetPx = .8;
    double maxShortSec = 1./30.;
    double maxLongSec = 1./15.;
    double targetSNR = 10.;     // Linear, i.e. 20 dB
    int maxShortCount = 6;
    int maxLongRatio = 8;
};
struct Plan {
    double shortSec = 0.;
    int shortCount = 0;
    double longSec = 0.;        // Optional single exposure, background only
    double retrySec = 0.;       // New probe required, don't capture the burst yet
    double staticSNR = 0.;      // Ideal independent-noise estimate before registration
    double shortOnlySNR = 0.;
    bool minTimeBinds = false;  // Can't guarantee highlight or motion target
    bool clippedAtMinimum = false;
    bool targetMet = false;
};

inline Plan planBurst(const Scene& s, const Config& c) {
    check(positive(c.minSec) && positive(c.maxSec) && c.minSec<=c.maxSec
          && positive(c.highlightTarget) && c.highlightTarget<.98
          && positive(c.blurBudgetPx) && positive(c.maxShortSec)
          && positive(c.maxLongSec) && positive(c.targetSNR)
          && c.maxShortCount>=1 && c.maxShortCount<=64
          && c.maxLongRatio>=1 && c.maxLongRatio<=8, "planner settings");
    check(positive(s.probeSec) && s.probeSec>=c.minSec && s.probeSec<=c.maxSec
          && nonnegative(s.highlight) && s.highlight<=1.
          && nonnegative(s.shadow) && s.shadow<=1.
          && nonnegative(s.subjectPxSec) && nonnegative(s.backgroundPxSec), "probe");
    s.noise.variance(0.);
    Plan p;
    if (s.clipped || s.highlight>=.98) {
        if (s.probeSec>c.minSec) {
            p.retrySec = std::max(c.minSec, s.probeSec/4.);
            return p;
        }
        p.clippedAtMinimum = true;
    }
    const auto motionLimit = [&](double speed) {
        return speed>0. ? c.blurBudgetPx/speed : c.maxSec;
    };
    const double highlightLimit = s.highlight>0. ?
        s.probeSec*c.highlightTarget/s.highlight : c.maxSec;
    const double upper = std::min({highlightLimit, c.maxShortSec, c.maxSec,
        motionLimit(std::max(s.subjectPxSec,s.backgroundPxSec))});
    p.minTimeBinds = upper<c.minSec || p.clippedAtMinimum;
    p.shortSec = p.clippedAtMinimum ? c.minSec : std::max(c.minSec,upper);

    // A clipped probe at minimum exposure cannot recover detail in the protected ROI.
    // Keep a best-effort short frame and surface the warning to the caller.
    const double x = s.shadow*p.shortSec/s.probeSec;
    const auto snrSquared = [&](double signal) {
        return signal*signal/s.noise.variance(signal);
    };
    const double one = snrSquared(x);
    const double goal = c.targetSNR*c.targetSNR;
    const auto finish = [&](int n, double longSec, double extra) {
        p.shortCount = n;
        p.longSec = longSec;
        p.shortOnlySNR = std::sqrt(n*one);
        p.staticSNR = std::sqrt(n*one+extra);
        p.targetMet = n*one+extra >= goal;
        return p;
    };
    if (p.clippedAtMinimum || x>=.98 || x==0.) {
        auto out = finish(1,0.,0.);
        out.targetMet = false;
        out.staticSNR = out.shortOnlySNR = 0.; // no reliable estimate
        return out;
    }
    const int base = std::min(3,c.maxShortCount);
    for (int n=1; n<=base; ++n)
        if (n*one>=goal) return finish(n,0.,0.);

    // Try the shortest useful bracket for static regions; motion falls back to shorts.
    double bestT=0., bestExtra=0.;
    if (!s.widespreadMotion) {
        const double cap=std::min({c.maxSec,c.maxLongSec,motionLimit(s.backgroundPxSec)});
        for (int m=2; m<=c.maxLongRatio; m*=2) {
            const double t=m*p.shortSec;
            if (t>cap || m*x>=.95) break;
            bestExtra=snrSquared(m*x);
            bestT=t;
            if (base*one+bestExtra>=goal) return finish(base,t,bestExtra);
        }
    }
    for (int n=base+1; n<=c.maxShortCount; ++n)
        if (n*one>=goal) return finish(n,0.,0.);
    // Keep a bounded burst even if the quality target cannot be reached.
    if (bestExtra > (c.maxShortCount-base)*one)
        return finish(base,bestT,bestExtra);
    return finish(c.maxShortCount,0.,0.);
}

struct Sample {
    double value;       // Linear signal at its native exposure; allow negative black noise
    double actualSec;   // Actual exposure time, not the requested value
    Noise noise;
    double confidence;  // Registration and visibility confidence in [0,1]
};
struct Fusion {
    double value;       // Linear radiance scaled to reference exposure
    int used;
    bool valid;
};

// Input: registered samples at one location, same CFA channel and gain.
// v uses the reference as a plug-in prediction to reduce noise-dependent weighting bias.
// A confidence of zero explicitly excludes occlusion, motion blur and disocclusion.
inline Fusion fuse(const Sample& ref, const std::vector<Sample>& others,
                   double sigmaGate=3., double clip=.98) {
    const auto valid = [](const Sample& a) {
        return std::isfinite(a.value) && positive(a.actualSec)
            && nonnegative(a.confidence) && a.confidence<=1.;
    };
    check(valid(ref) && positive(sigmaGate) && positive(clip) && clip<=1., "pixel inputs");
    if (ref.value>=clip || ref.confidence<=0.) return {ref.value,0,false};
    const double v0=ref.noise.variance(ref.value);
    double weights=ref.confidence/v0, sum=ref.value*weights;
    int used=1;
    for (const auto& a: others) {
        check(valid(a),"aligned sample");
        if (a.confidence==0. || a.value>=clip) continue;
        const double m=a.actualSec/ref.actualSec;
        const double expected=ref.value*m;
        if (expected>=clip) continue;
        const double y=a.value/m, v=a.noise.variance(expected)/(m*m);
        const double z=std::abs(y-ref.value)/std::sqrt(v+v0);
        if (z>=sigmaGate) continue;
        const double q=1.-(z/sigmaGate)*(z/sigmaGate);
        const double w=a.confidence*q*q/v;
        sum+=y*w;
        weights+=w;
        ++used;
    }
    return {sum/weights,used,true};
}
} // namespace xcam
