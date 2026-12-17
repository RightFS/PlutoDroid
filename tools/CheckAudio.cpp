// Host-only synthesized IQ tests. No microphone or RF hardware.
#include "../app/src/main/cpp/modem.h"
#include <cstdio>
using namespace pluto;
static float component(const std::vector<int16_t>& pcm, int tone, int channel=0){
    std::complex<double> sum{};
    for(int j=24000;j<48000;j++)
        sum+=double(pcm[j*2+channel])*std::polar(1.,-tau*j*tone/48000);
    return float(abs(sum)/12000);
}
static std::vector<int16_t> run(Mode mode,int sign=1){
    std::vector<int16_t> input(1000000),out(100000);
    double phase=0;
    for(int k=0;k<500000;k++) {
        double t=tau*k/500000;
        double a=sin(1000*t),b=sin(2000*t);
        double amp=1000;
        if(mode==AM || mode==AM_WIDE)amp+=500*a;
        if(mode==STEREO)phase+=tau*75000*(.16*(a+b)+.16*(a-b)*cos(t*38000)+.1*cos(t*19000))/500000;
        else if(mode<=FM)phase+=tau*(mode==WFM?40000:1500)*a/500000;
        else if(mode==USB||mode==LSB||mode==DSB)phase=t*1000*sign;
        input[2*k]=int16_t(amp*cos(phase+62500*t));
        input[2*k+1]=int16_t(amp*sin(phase+62500*t));
    }
    Receiver rx(mode,62500);
    int count=0;
    for(int j=0;j<500000;j+=8191)count+=rx.process(&input[j*2],std::min(8191,500000-j),&out[count],.5,-100);
    if(count!=96000)exit(1);
    return out;
}
int main(){
    for(int m=WFM;m<=DSB;m++){
        auto pcm=run(Mode(m),m==LSB?-1:1);
        float v=component(pcm,m==CW?700:1000);
        printf("mode %d recovered %.0f\n",m,v);
        if(v<500) return 2;
        if(m==STEREO && (component(pcm,1000,1)>v*.2 || component(pcm,2000,1)<500)) return 3;
        if(m==USB||m==LSB){
            auto wrong=run(Mode(m),m==LSB?1:-1);
            printf("opposite sideband %.1f\n",component(wrong,1000));
            if(component(wrong,1000)>v*.1)return 4;
        }
    }
    VoiceTx tx;
    Receiver rx(NFM,0);
    std::vector<int16_t> pcm(102400),iq(32000),mic(512);
    int n=0;
    for(int j=0;j<32;j++){
        for(int i=0;i<512;i++)mic[i]=3000*sin(tau*1000*i/16000);
        if(tx.process(mic.data(),512,iq.data())!=32000)return 5;
        for(auto &v:iq)v/=16;
        n+=rx.process(iq.data(),16000,pcm.data()+n,.5,-100);
    }
    printf("NFM voice loopback %.0f\n",component(pcm,1000));
    if(component(pcm,1000)<500)return 6;
}
