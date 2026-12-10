#pragma once
#include "dsp.hpp"
#include <cmath>
#include <complex>
#include <numbers>

namespace dsd {
inline constexpr double pi=std::numbers::pi;
struct NoiseTransfer {
    explicit NoiseTransfer(NoiseShaper preset,unsigned bit_rate) : pairs((preset.order-1)/2) {
        if (preset.peak==0) {
            a1={-1.903186776492265,-1.7894126775335806,-1.7183261716635265};
            a2={.9294295136825974,.8140866019227109,.7420198956254737};
            b1.fill(-2.);
            last=.84715207505536;
            return;
        }
        constexpr std::array<double,3> nodes7={.4058451514,.7415311856,.9491079123};
        constexpr std::array<double,2> nodes5={.5384693101,.9061798459};
        double numerator=2;
        for (unsigned i=0;i<pairs;++i) {
            const double angle=2*pi*preset.zero_band*(pairs==2?nodes5[i]:nodes7[i])/bit_rate;
            b1[i]=-2*std::cos(angle);
            numerator*=2-b1[i];
        }
        // Place analog Butterworth poles, bilinear-transform them, and tune the monic NTF at Nyquist.
        const auto poles=[&](double cutoff) {
            double denominator=1;
            for (unsigned i=0;i<=pairs;++i) {
                const double angle=pi*(2*i+preset.order+1)/(2*preset.order);
                const auto analog=std::polar(cutoff,angle);
                const auto pole=(1.+analog)/(1.-analog);
                if (i==pairs) { last=pole.real(); denominator*=1+last; }
                else {
                    a1[i]=-2*pole.real();
                    a2[i]=std::norm(pole);
                    denominator*=1-a1[i]+a2[i];
                }
            }
            return numerator/denominator;
        };
        double lo=0,hi=.5;
        for (unsigned i=0;i<55;++i) {
            const double mid=(lo+hi)*.5;
            if (poles(mid)<preset.peak) lo=mid; else hi=mid;
        }
        poles((lo+hi)*.5);
    }
    unsigned pairs;
    std::array<double,3> a1{},a2{},b1{};
    double last=0.;
};

}
