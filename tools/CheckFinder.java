import org.plutodroid.Finder;
import java.nio.*;
import java.util.*;

class CheckFinder {
    static final int RATE = 2500000;
    static final long LO = 433850000L;
    static final Random random = new Random(433);
    static long n;
    static byte[] iq(int offset, int count, boolean signal) {
        var b = ByteBuffer.allocate(4*count).order(ByteOrder.LITTLE_ENDIAN);
        for (int j=0; j<count; j++, n++) {
            double angle = 2*Math.PI*n*offset/RATE;
            double jammer = -2*Math.PI*n*318700/RATE;
            double amp = signal && n%2500 < 1150 ? 230 : 0;
            b.putShort((short)(310+240*Math.cos(jammer)+amp*Math.cos(angle)+12*random.nextGaussian()));
            b.putShort((short)(70+240*Math.sin(jammer)+amp*Math.sin(angle)+12*random.nextGaussian()));
        }
        return b.array();
    }
    public static void main(String[] args) {
        var f = new Finder(LO,18);
        for (int i=0;i<80;i++) f.feed(iq(0,32768,false));
        if(!f.getReady() || f.getStrongest()!=null) throw new AssertionError("Background trigger");
        for(int hz : new int[]{433920000,433420000,433000000,434790000,434125600,432900000}) {
            f.takeSpectrum();
            for(int j=0;j<12;j++) f.feed(iq((int)(hz-LO),3851,true));
            var hit = f.getStrongest();
            System.out.println(hz+" -> "+hit);
            if(hit==null || Math.abs(hit.getHz()-hz)>1000) throw new AssertionError("Miss");
        }
        // Flush the last partial FFT frame before the out-of-band case.
        f.feed(iq(0,4096,false));
        f.takeSpectrum();
        for(int j=0;j<15;j++) f.feed(iq(1170000,4096,true));
        if(f.getStrongest()!=null) throw new AssertionError("Out of band "+f.getStrongest());
    }
}
