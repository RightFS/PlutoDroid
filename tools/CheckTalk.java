import java.util.*;
import java.io.*;
import org.plutodroid.*;

// A closed, in-memory IIOD stand-in: no USB, audio or network access.
class CheckTalk implements TxPort {
    static final String POWER="OUTPUT altvoltage1 powerdown", GAIN="OUTPUT voltage0 hardwaregain";
    static final String RATE="OUTPUT voltage0 sampling_frequency";
    final Node phy=new Node("phy","phy",List.of(),Map.of());
    final Node dac=new Node("dac","dac",List.of(RATE+"_available"), Map.of(0,"le:S16/16>>0",1,"le:S16/16>>0"));
    final Map<String,String> initial=Map.of(POWER,"0",GAIN,"-10",RATE,"30720000",
        "OUTPUT altvoltage1 frequency","2450000000","OUTPUT voltage0 rf_bandwidth","18000000");
    final Map<String,String> values=new HashMap<>(initial);
    boolean open,fail,held;
    int frames, reports;
    int sps=500000;
    boolean abortHandshake;
    double expectedGain=-30.25;
    final ByteArrayOutputStream sent=new ByteArrayOutputStream();
    String dacRate="30720000";
    public String attr(Node n,String key) {
        if(key.equals(GAIN+"_available"))return "[-89.75 0.25 0]";
        return n==dac ? (key.equals(RATE)?dacRate:values.get(RATE)+" "+sps) : values.get(key);
    }
    public void setAttr(Node n,String key,String value) {
        if(n==dac) dacRate=value;
        else values.put(key,value);
    }
    public int command(String line) {
        if(line.contains("CYCLIC")) throw new AssertionError("cyclic mode");
        if(line.startsWith("OPEN ")) open=true;
        if(line.startsWith("WRITEBUF ") && abortHandshake)held=false;
        if(line.startsWith("CLOSE ")) {
            if(!values.get(POWER).equals("1") || !values.get(GAIN).equals("-89.75")) throw new AssertionError();
            open=false;
        }
        return 0;
    }
    public void sendIq(byte[] iq) {
        if(!open || !values.get(POWER).equals("0") || !dacRate.equals(""+sps))throw new AssertionError();
        if(!held && !Arrays.equals(iq,new byte[64000]))throw new AssertionError("sent after stop");
        if(Double.parseDouble(values.get(GAIN))!=expectedGain)throw new AssertionError("TX gain");
        sent.writeBytes(iq);
        frames++;
        if(fail)throw new IllegalStateException("simulated USB error");
    }
    void check(boolean transmit, boolean broken, boolean cancelled) {
        held=transmit;
        fail=broken;
        try {
            TalkKt.talk(this,phy,dac,145500000L,-30.25,()->held && frames<3,()->{ reports++; return kotlin.Unit.INSTANCE; },()->{
                if(cancelled)held=false;
                return new byte[64000];
            });
            if(broken)throw new AssertionError();
        } catch(IllegalStateException e) {
            if(!broken || !e.getMessage().contains("simulated"))throw e;
        }
        if(open || !values.equals(initial) || !dacRate.equals("30720000"))throw new AssertionError("not restored");
        if(reports!=(transmit&&!cancelled&&!broken?1:0))throw new AssertionError("incorrect TX status");
        if(frames!=(!transmit||cancelled?0:broken?1:3))throw new AssertionError();
    }
    void packet(int rate, boolean cancel, boolean broken) {
        expectedGain=-60.75;
        sps=rate;
        var data=new byte[48003];
        new Random(rate).nextBytes(data);
        var input=new PacketInput(new DataInputStream(new ByteArrayInputStream(data)),true,16001L);
        held=true;
        fail=broken;
        abortHandshake=cancel;
        try {
            TalkKt.sendPacket(this,phy,dac,433920000L,sps,expectedGain,()->held,
                ()->{reports++;return kotlin.Unit.INSTANCE;},input);
            if(broken)throw new AssertionError();
        } catch(IllegalStateException e) {
            if(!broken || !e.getMessage().contains("simulated"))throw e;
        }
        if(open || !values.equals(initial) || !dacRate.equals("30720000"))throw new AssertionError("not restored");
        if(reports!=(cancel||broken?0:1) || frames!=(cancel||broken?1:3))throw new AssertionError("frame count");
        var expected=new byte[frames*64000];
        if(!cancel){
            var raw=Iq12.INSTANCE.unpack(data,broken?48000:data.length);
            for(int i=0;i<raw.length;i+=2){
                int v=((raw[i]&255)|(raw[i+1]<<8))<<4;
                expected[i]=(byte)v;
                expected[i+1]=(byte)(v>>8);
            }
        }
        if(!Arrays.equals(expected,sent.toByteArray()))throw new AssertionError("IQ mismatch at "+Arrays.mismatch(expected,sent.toByteArray()));
    }
    static void builder(){
        if(!PacketsKt.packetBits("00 aF",true).equals("0000000010101111"))throw new AssertionError();
        for(var encoding:Encoding.values()){
            var pkt=new Packet("01",encoding,100,200,300,25000,6000,1);
            var iq=pkt.synthesize();
            int samples=encoding==Encoding.PPM?23400:encoding==Encoding.PWM?23350:23100;
            if(iq.length!=samples*4)throw new AssertionError("duration");
            if(encoding==Encoding.FSK && (iq[5000*4+1]*iq[5001*4+3]>=0 || iq[5050*4+1]*iq[5051*4+3]<=0))throw new AssertionError("FSK phase");
            if(encoding==Encoding.NRZ && (iq[5000*4+1]!=0 || iq[5050*4+1]!=64))throw new AssertionError("NRZ");
        }
        try { new Packet("1".repeat(2000),Encoding.PPM,500,2000,4000,0,6000,32); throw new AssertionError(); }
        catch(IllegalArgumentException expected){}
        for(long hz:new long[]{100000000,121500000,145500000,156800000}) {
            if(PacketsKt.packetChannel(hz))throw new AssertionError("band guard");
        }
    }
    public static void main(String[] args) {
        for(long f:new long[]{100000000,121500000,125000000,156800000,915000000})
            if(TalkKt.voiceChannel(f))throw new AssertionError();
        new CheckTalk().check(false,false,false);
        new CheckTalk().check(true,false,true);
        new CheckTalk().check(true,true,false);
        new CheckTalk().check(true,false,false);
        builder();
        var fake=new CheckTalk();
        for(double invalid:new double[]{-89.76,0.25,-30.1,Double.NaN}){
            try {
                TalkKt.talk(fake,fake.phy,fake.dac,145500000L,invalid,()->true,
                    ()->kotlin.Unit.INSTANCE,()->{throw new AssertionError("invalid gain reached TX");});
                throw new AssertionError("accepted invalid TX");
            } catch(IllegalArgumentException expected) {}
            if(fake.open || !fake.values.equals(fake.initial))throw new AssertionError();
        }
        fake.values.put(RfKt.RX_GAIN,"52");
        fake.values.put(RfKt.RX_MODE,"slow_attack");
        var caps=new RfCaps(new GainRange(-3,1,62),new GainRange(-89.75,.25,0),
                List.of("slow_attack","manual","fast_attack","hybrid"),2402000000L);
        var actual=RfKt.applyRx(fake,fake.phy,new RfProfile("manual",73,-30),caps);
        if(!actual.getLimited() || actual.getGain()!=62)throw new AssertionError("gain clamp");
        for(String mode:caps.getModes()){
            actual=RfKt.applyRx(fake,fake.phy,new RfProfile(mode,40,-30),caps);
            if(!mode.equals(actual.getMode()) || actual.getLimited())throw new AssertionError("RX mode");
        }
        System.out.println("PASS RX clamp, four modes, TX step / bounds");
        for(int rate:new int[]{500000,1000000,2000000,2500000,3000000,4000000}){
            new CheckTalk().packet(rate,false,false);
            new CheckTalk().packet(rate,true,false);
            new CheckTalk().packet(rate,false,true);
        }
        System.out.println("PASS 4 encodings, 6 DAC rates, IQ conversion, padding, cancellation, TX error recovery");
        System.out.println("PASS receive-only guard, early release, I/O fault, noncyclic streaming and restoration");
    }
}
