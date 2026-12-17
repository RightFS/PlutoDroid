#include <jni.h>
#include "modem.h"
using namespace pluto;
extern "C" JNIEXPORT jlong JNICALL Java_org_plutodroid_Modem_create(JNIEnv*, jobject, jint mode, jint offset, jint us) {
    return reinterpret_cast<jlong>(new Receiver(Mode(mode),offset,us));
}
extern "C" JNIEXPORT void JNICALL Java_org_plutodroid_Modem_release(JNIEnv*, jobject, jlong h) {
    delete reinterpret_cast<Receiver*>(h);
}
extern "C" JNIEXPORT jint JNICALL Java_org_plutodroid_Modem_receive(JNIEnv* e,jobject,jlong h,jbyteArray iq,jshortArray pcm,jfloat volume,jfloat gate,jfloatArray stats) {
    int n=e->GetArrayLength(iq)/4;
    if(!h || e->GetArrayLength(pcm)<n/5+4 || e->GetArrayLength(stats)<2) return -1;
    auto *rx=reinterpret_cast<Receiver*>(h);
    auto *a=e->GetByteArrayElements(iq,nullptr);
    auto *b=e->GetShortArrayElements(pcm,nullptr);
    int count=rx->process(reinterpret_cast<int16_t*>(a),n,b,volume,gate);
    e->ReleaseShortArrayElements(pcm,b,0);
    e->ReleaseByteArrayElements(iq,a,JNI_ABORT);
    float values[]={rx->level(),rx->stereo()?1.f:0.f};
    e->SetFloatArrayRegion(stats,0,2,values);
    return count;
}
extern "C" JNIEXPORT jlong JNICALL Java_org_plutodroid_Modem_voice(JNIEnv*,jobject) {
    return reinterpret_cast<jlong>(new VoiceTx());
}
extern "C" JNIEXPORT void JNICALL Java_org_plutodroid_Modem_endVoice(JNIEnv*,jobject,jlong h) {
    delete reinterpret_cast<VoiceTx*>(h);
}
extern "C" JNIEXPORT jint JNICALL Java_org_plutodroid_Modem_modulate(JNIEnv *e,jobject,jlong h,jshortArray pcm,jbyteArray iq) {
    if(!h || e->GetArrayLength(pcm)!=512 || e->GetArrayLength(iq)!=64000) return -1;
    auto *a=e->GetShortArrayElements(pcm,nullptr);
    auto *b=e->GetByteArrayElements(iq,nullptr);
    int count=reinterpret_cast<VoiceTx*>(h)->process(a,512,reinterpret_cast<int16_t*>(b));
    e->ReleaseByteArrayElements(iq,b,0);
    e->ReleaseShortArrayElements(pcm,a,JNI_ABORT);
    return count*2;
}

// Rank WFM candidates using recovered pilot, occupied channel power and FM phase variance.
// This is a station finder, not an identification of broadcast content.
extern "C" JNIEXPORT jfloat JNICALL Java_org_plutodroid_Modem_score(JNIEnv* e,jobject,jbyteArray iq) {
    int count=e->GetArrayLength(iq)/4;
    auto *data=e->GetByteArrayElements(iq,nullptr);
    auto *raw=reinterpret_cast<int16_t*>(data);
    Filter channel(61,2,100000,500000);
    Osc pilot(-19000,250000);
    IQ sum{},previous{};
    double power=0,energy=0,dc=0;
    int n=0;
    for(int j=count/5;j<count;j++){
        IQ x(float(((raw[2*j]&4095)^2048)-2048),float(((raw[2*j+1]&4095)^2048)-2048));
        if(!channel.push(x,x)) continue;
        auto d=x*std::conj(previous);
        previous=x;
        float y=atan2f(d.imag(),d.real())*float(250000/(tau*75000));
        sum+=pilot.next()*y;
        dc+=y;
        power+=std::norm(x);
        energy+=y*y;
        n++;
    }
    e->ReleaseByteArrayElements(iq,data,JNI_ABORT);
    if(!n)return 0;
    float pilotLevel=std::abs(sum)/n, rms=sqrt(energy/n);
    if(rms<.02f || fabs(dc/n)>.46 || power/n<4) return 0;
    if(pilotLevel>.017f && pilotLevel>.022f*rms) return 2+pilotLevel/rms;
    if(rms<.54f && power/n>64) return 1-rms;
    return 0;
}

// Packed result: upper 32 bits = clipped components, lower 32 = maximum absolute sample.
// Use the existing native library for a single pass over I and Q without allocating a copy.
extern "C" JNIEXPORT jlong JNICALL Java_org_plutodroid_Modem_measureRails(JNIEnv* env,jobject,jbyteArray raw) {
    const int n = env->GetArrayLength(raw) / 2;
    auto *bytes = static_cast<const unsigned char*>(env->GetPrimitiveArrayCritical(raw,nullptr));
    if (!bytes) return 0;
    int peak = 0, clipped = 0;
    for (int i=0;i<n;++i) {
        const int code = bytes[2*i] | ((bytes[2*i+1] & 15) << 8);
        clipped += (code==2047 || code==2048);
        const int amp = code>=2048 ? 4096-code : code;
        peak = amp>peak ? amp : peak;
    }
    env->ReleasePrimitiveArrayCritical(raw,const_cast<unsigned char*>(bytes),JNI_ABORT);
    return (static_cast<jlong>(clipped)<<32) | peak;
}
