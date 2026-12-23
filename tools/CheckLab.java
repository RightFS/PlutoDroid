import org.plutodroid.*;
import java.nio.*;
import java.util.*;

class CheckLab {
    static final int RATE=512000;
    static final String BITS="100101011010010111101000";
    static final Random random=new Random(433);
    static double phase;
    static void check(boolean ok,String label) {
        if (!ok) throw new AssertionError(label);
    }
    static void tone(ByteBuffer b,int length,int hz,int amp) {
        for (int n=0;n<length;n++) {
            phase+=2*Math.PI*hz/RATE;
            b.putShort((short)((int)(amp*Math.cos(phase)+random.nextGaussian()*4)&4095));
            b.putShort((short)((int)(amp*Math.sin(phase)+random.nextGaussian()*4)&4095));
        }
    }
    static Lab analyze(ByteBuffer b) {
        Lab l=new Lab(b.position()/4,RATE);
        for (int p=0;p<b.position();p+=4124)
            l.feed(Arrays.copyOfRange(b.array(),p,Math.min(p+4124,b.position())));
        return l.finish();
    }
    static void pulses(boolean pwm) {
        var b=ByteBuffer.allocate(800000).order(ByteOrder.LITTLE_ENDIAN);
        tone(b,3000,0,0);
        for (int n=0;n<4;n++) {
            for (char bit:BITS.toCharArray()) {
                int duration=bit=='0'?200:600;
                tone(b,pwm?duration:200,-81000,1250);
                tone(b,pwm?200:duration,0,0);
            }
            if (!pwm) tone(b,200,-81000,1250);
            tone(b,6000,0,0);
        }
        var l=analyze(b);
        var p=new Pulses(l,null);
        var file=new Sub(433920000L,"FuriHalSubGhzPresetOok650Async",p).render();
        var timing=Sub.Companion.parse(file).getTimings();
        check(timing.decode(pwm).getCommon().getKey().equals(BITS),"sub timings");
        check(p.getEdges().size()==(pwm?96:100),"pulse count");
        var c=p.getCandidates().stream().filter(x->x.getEncoding().equals(pwm?"PWM":"PPM")).findFirst().orElseThrow();
        check(c.getCommon().getKey().equals(BITS) && c.getCommon().getValue()==4,"repeated bits");
        check(c.getGroups().size()==1 && c.getGroups().get(0).size()==4,"frame grouping");
        int period=6000+(pwm?0:200);
        for (char bit:BITS.toCharArray()) period+=bit=='0'?400:800;
        for (int j=0;j<4;j++) {
            var frame=c.getFrames().get(j);
            check(Math.abs(frame.getStart()-(3000+j*period))<=4,"frame start");
            check(Math.abs(frame.getEnd()-(3000+(j+1)*period-6000-(pwm?200:0)))<=4,"frame end");
        }
        var ref=new LabSnapshot(1,51200,434000000L,p);
        check(ref.getPeakHz()==433919000L && ref.getStartMs()==100.0,"frequency and time");
        check(c.hex(BITS).equals("95A5E8"),"hex");
        check(new Pulses(l,1f).getEdges().isEmpty(),"manual threshold");
    }
    public static void main(String[] args) {
        var diff=new FrameDiff("0011?0","011?1101");
        check(diff.getChanged().equals(List.of(1,5)) && diff.getUnknown()==2 && diff.getExtra()==2,"bit differences");
        var raw=new Timings(1,1,300000);
        for (int j=0;j<300;j++) raw.getEdges().add(new Pulse(j*1000,250,750));
        var text=new Sub(433920000L,"FuriHalSubGhzPresetOok650Async",raw).render();
        check(text.lines().filter(x->x.startsWith("RAW_Data:")).count()==2,"multi-line");
        check(Sub.Companion.parse(text).render().equals(text),"sub round trip");
        try {
            Sub.Companion.parse(text.replaceFirst("-750","750"));
            throw new AssertionError("sign validation");
        } catch (IllegalArgumentException expected) {}
        var bin=Sub.Companion.parse("Filetype: Flipper SubGhz Key File\nVersion: 1\nFrequency: 433920000\n"+
            "Preset: FuriHalSubGhzPresetOok650Async\nProtocol: BinRAW\nBit: 12\nTE: 100\nBit_RAW: 8\nData_RAW: 37\nBit_RAW: 4\nData_RAW: 0C\n");
        check(bin.getTimings().getEdges().equals(List.of(new Pulse(0,200,100),new Pulse(300,500,200))),"BinRAW leading silence and block merge");
        var aim=SatelliteKt.pointing(30,110,110);
        check(Math.abs(aim.getFirst()-180)<1e-6 && Math.abs(aim.getSecond()-55.02)<0.1,"satellite pointing");
        check(SatelliteKt.pointing(0,0,180).getSecond()<0,"below horizon");
        pulses(true);
        pulses(false);
        var b=ByteBuffer.allocate(800000).order(ByteOrder.LITTLE_ENDIAN);
        for(int hz:new int[]{-93000,58000}) {
            b.clear();
            tone(b,200000,hz,1024);
            var l=analyze(b);
            var s=l.getSpectrum().getPeaks();
            check(Math.abs(s[256+hz/1000]+6.02)<0.1,"signed FFT and amplitude");
            check(Math.abs(l.getFrequency()[800]-hz)<1000,"phase");
            check(new Pulses(l,null).getCandidates().isEmpty(),"constant tone");
        }
        b.clear();
        for(int j=0;j<100;j++) tone(b,1000,j%2==0?-36000:26000,1500);
        var tones=new Pulses(analyze(b),null).getTones();
        check(tones!=null && tones.getFirst()==-36000 && tones.getSecond()==26000,"FSK modes");
        b.clear();
        tone(b,200000,0,0);
        check(new Pulses(analyze(b),null).getCandidates().isEmpty(),"noise");
        b.clear(); b.putInt(0); check(new Pulses(analyze(b),null).getEdges().isEmpty(),"silent tail");
        System.out.println("Lab checks passed");
    }
}
