#include "camera_core.hpp"

#include <cmath>
#include <initializer_list>
#include <iostream>
#include <limits>
#include <stdexcept>

namespace {
int total = 0;
int failures = 0;

void check(bool ok, const char* label) {
    ++total;
    if (!ok) {
        ++failures;
        std::cerr << "FAIL: " << label << '\n';
    }
}

void near(double actual, double expected, const char* label) {
    const bool ok = std::isfinite(actual) &&
                    std::abs(actual - expected) <= 1e-10 * (1.0 + std::abs(expected));
    check(ok, label);
    if (!ok) std::cerr << "  got " << actual << ", expected " << expected << '\n';
}

template <typename Func>
void invalid(Func call, const char* label) {
    try {
        call();
    } catch (const std::invalid_argument&) {
        check(true, label);
        return;
    } catch (...) {
        std::cerr << "  wrong exception type\n";
    }
    check(false, label);
}

void testShutter() {
    using namespace xcam;
    constexpr double fps = 60000.0 / 1001.0;
    near(shutterSeconds(25, 180), 1.0 / 50, "25p 180 degrees");
    near(shutterSeconds(24, 172.8), 1.0 / 50, "24p 172.8 degrees");
    near(shutterSeconds(50, 180), 1.0 / 100, "50p 180 degrees");
    near(shutterSeconds(fps, 180), 1001.0 / 120000, "fractional capture rate");
    near(shutterSeconds(24, 360), 1.0 / 24, "full frame interval");
    near(angleDegrees(24, 0.020), 172.8, "actual angle from exposure");
    near(angleDegrees(fps, shutterSeconds(fps, 144)), 144, "fractional rate round trip");
    invalid([] { shutterSeconds(24, 360.01); }, "angle exceeds 360");
}

void testFocus() {
    using namespace xcam;
    near(pullFocus(0, 4, -1, 4), 0, "clamp before start");
    near(pullFocus(0, 4, 0, 4), 0, "focus start");
    near(pullFocus(0, 4, 1, 4), 0.4140625, "quintic at one quarter");
    near(pullFocus(0, 4, 2, 4), 2, "focus midpoint");
    near(pullFocus(4, 0, 1, 4), 3.5859375, "reverse quintic");
    near(pullFocus(4, 0, 4, 4), 0, "reverse end");
    near(pullFocus(1, 3, 5, 4), 3, "clamp after end");
    near(pullFocus(2, 2, 0.7, 3), 2, "equal focus endpoints");
    bool forward = true, reverse = true;
    double prevUp = 1, prevDown = 5;
    for (int i = 1; i <= 100; ++i) {
        const double up = pullFocus(1, 5, i * 0.02, 2);
        const double down = pullFocus(5, 1, i * 0.02, 2);
        forward = forward && prevUp <= up && up <= 5;
        reverse = reverse && prevDown >= down && down >= 1;
        prevUp = up;
        prevDown = down;
    }
    check(forward, "monotone forward focus");
    check(reverse, "monotone reverse focus");
    invalid([] { pullFocus(-1, 2, 0, 1); }, "negative start focus");
    invalid([] { pullFocus(1, -2, 0, 1); }, "negative end focus");
}

void testRatesAndInvalidInputs() {
    using namespace xcam;
    near(slowFactor(50, 25), 2, "half speed playback");
    near(slowFactor(24, 48), 0.5, "double speed playback");
    near(slowFactor(60000.0 / 1001, 24), 2500.0 / 1001, "fractional slow factor");
    const double nan = std::numeric_limits<double>::quiet_NaN();
    const double inf = std::numeric_limits<double>::infinity();
    for (double x : {0.0, -1.0, nan, inf, -inf}) {
        invalid([x] { shutterSeconds(x, 180); }, "invalid shutter frame rate");
        invalid([x] { shutterSeconds(25, x); }, "invalid shutter angle");
        invalid([x] { pullFocus(0, 4, 1, x); }, "invalid focus duration");
        invalid([x] { slowFactor(x, 24); }, "invalid capture rate");
        invalid([x] { slowFactor(24, x); }, "invalid project rate");
    }
    for (double x : {nan, inf, -inf}) {
        invalid([x] { pullFocus(x, 4, 1, 2); }, "non-finite start focus");
        invalid([x] { pullFocus(0, x, 1, 2); }, "non-finite end focus");
        invalid([x] { pullFocus(0, 4, x, 2); }, "non-finite focus time");
    }
}
}  // namespace

int main() {
    for (auto test : {testShutter, testFocus, testRatesAndInvalidInputs}) {
        try {
            test();
        } catch (const std::exception& e) {
            check(false, e.what());
        } catch (...) {
            check(false, "unexpected exception");
        }
    }
    std::cout << total << " checks, " << failures << " failures\n";
    return failures ? 1 : 0;
}
