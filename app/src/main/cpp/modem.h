// SPDX-License-Identifier: GPL-2.0-or-later
#pragma once
#include <algorithm>
#include <cmath>
#include <complex>
#include <cstdint>
#include <vector>
namespace pluto {
using IQ = std::complex<float>;
constexpr double tau = 6.283185307179586;
enum Mode { WFM, STEREO, NFM, FM, AM, AM_WIDE, USB, LSB, CW, DSB };

// Windowed-sinc decimator. The two lanes can carry IQ or the stereo sum/difference.
class Filter {
    std::vector<float> taps;
    std::vector<IQ> ring;
    int head=0, phase=0, stride;
public:
    Filter(int n, int step, float cutoff, int rate): taps(n), ring(2*n), stride(step) {
        double sum=0;
        for(int i=0;i<n;i++){
            int j=i-n/2;
            double w=.42-.50*cos(tau*i/(n-1))+.08*cos(2*tau*i/(n-1));
            taps[i]=w*(j ? sin(tau*cutoff*j/rate)/(M_PI*j) : 2.0*cutoff/rate);
            sum+=taps[i];
        }
        for(auto &v:taps) v/=sum;
    }
    bool push(IQ x, IQ &result){
        int n=(int)taps.size();
        if(--head<0) head=n-1;
        ring[head]=ring[head+n]=x;
        if(++phase!=stride) return false;
        phase=0;
        IQ a=ring[head+n/2]*taps[n/2];
        for(int i=0;i<n/2;i++) a+=(ring[head+i]+ring[head+n-1-i])*taps[i];
        result=a;
        return true;
    }
};

class Osc {
    IQ value{1,0}, delta;
    unsigned count=0;
public:
    Osc(double hz,double rate):delta(std::polar(1.f,float(tau*hz/rate))){}
    IQ next(){
        IQ out=value;
        value*=delta;
        if(!(++count%2048)) value/=std::abs(value);
        return out;
    }
};

class Receiver {
    const Mode mode;
    const bool wide;
    const float deemphasis;
    Osc mixer, bfo, pilot;
    Filter first, channel, audio;
    IQ prev{}, pilotIQ{}, dc{}, last{}, smooth{};
    float envelope=.05f, power=0, gain=0, blend=0;
    int resample=0;
    static int shift(Mode mode) {return mode==USB?1650:mode==LSB?-1650:0;}
    static int width(Mode mode){
        switch(mode) {
            case USB: case LSB:return 1370;
            case CW:return 330;
            case NFM:return 5500;
            case FM:return 8500;
            case AM_WIDE:return 8000;
            case AM:return 4400;
            default:return 3200;
        }
    }
public:
    Receiver(Mode m,int offset,int us=50): mode(m),wide(m==WFM||m==STEREO),
        deemphasis(1-exp(-1.0/(50000*us*1e-6))),
        mixer(-offset-shift(m),500000),bfo(m==CW?700:shift(m),50000),pilot(-19000,250000),
        first(wide?61:101,wide?2:10,wide?100000:15500,500000),
        channel(m==CW?401:201,1,width(m),50000),
        audio(wide?111:65,wide?5:1,wide?15000:(m==AM_WIDE?7600:m==AM?4300:3200),wide?250000:50000) {}
    float level() const {return 10*log10f(power+1e-12f);}
    bool stereo() const {return blend>.5f;}
    // 500 kS/s complex input, 48 kHz interleaved stereo PCM output.
    int process(const int16_t *in,int n,int16_t *out,float volume,float squelch) {
        int written=0;
        for(int k=0;k<n;k++) {
            auto signed12=[](int v){return float(((v&4095)^2048)-2048)/2048;};
            IQ x(signed12(in[k*2]), signed12(in[k*2+1]));
            if(!first.push(x*mixer.next(),x)) continue;
            if(!wide) channel.push(x,x);
            power+=(std::norm(x)-power)*(wide?.0002f:.001f);
            IQ pcm;
            if(wide||mode==NFM||mode==FM){
                IQ d=x*std::conj(prev);
                prev=x;
                float fm=atan2f(d.imag(),d.real())*float((wide?250000:50000)/(tau*(wide?75000:mode==NFM?2500:5000)));
                float difference=0;
                if(mode==STEREO) {
                    // Recover pilot phase coherently. Blend smoothly to mono if it disappears.
                    IQ ref=pilot.next();
                    pilotIQ+=.00045f*(fm*ref-pilotIQ);
                    float p=std::norm(pilotIQ);
                    blend+=.00008f*((p>.00055f?1.f:0.f)-blend);
                    IQ carrier=std::conj(ref)*pilotIQ;
                    difference=2*fm*blend*(carrier*carrier).real()/(p+1e-12f);
                }
                pcm=IQ(fm+difference,fm-difference);
            } else {
                float v=(mode==AM||mode==AM_WIDE)?std::abs(x):(x*bfo.next()).real();
                pcm=IQ(v,v);
            }
            if(!audio.push(pcm,pcm)) continue;
            dc+=.008f*(pcm-dc);
            pcm-=dc;
            if(wide||mode==FM||mode==NFM) {
                smooth+=(wide?deemphasis:.065f)*(pcm-smooth);
                pcm=smooth;
            }
            float mag=std::max(fabsf(pcm.real()),fabsf(pcm.imag()));
            envelope+=(mag>envelope?.03f:.00014f)*(mag-envelope);
            float target=(squelch<=-100 || level()>=squelch)?volume:0;
            gain+=.005f*(target-gain);
            pcm*=gain*.30f/std::max(envelope,wide?.15f:.003f);
            resample+=48;
            if(resample>=50) {
                resample-=50;
                IQ y=pcm+(last-pcm)*(resample/48.f);
                out[written++]=int16_t(32767*std::clamp(y.real(),-.97f,.97f));
                out[written++]=int16_t(32767*std::clamp(y.imag(),-.97f,.97f));
            }
            last=pcm;
        }
        return written;
    }
};

// 16 kHz speech -> 500 kS/s non-cyclic TX IQ, +/-2.5 kHz peak deviation.
class VoiceTx {
    Filter speech{49,1,2850,16000};
    float dc=0, previous=0, last=0;
    double angle=0;
    int clock=0;
public:
    int process(const int16_t *in,int n,int16_t *out) {
        int used=0;
        for(int k=0;k<n;k++) {
            float x=in[k]/32768.f;
            dc+=.09f*(x-dc);
            x-=dc;
            IQ v;
            speech.push({x+2*(x-previous),0},v);
            previous=x;
            float current=tanhf(5*v.real());
            while(clock<500000) {
                float y=last+(current-last)*(clock/500000.f);
                angle+=tau*2500*y/500000;
                if(angle>M_PI)angle-=tau;
                if(angle<-M_PI)angle+=tau;
                out[used++]=int16_t(16000*cos(angle));
                out[used++]=int16_t(16000*sin(angle));
                clock+=16000;
            }
            clock-=500000;
            last=current;
        }
        return used;
    }
};
}
