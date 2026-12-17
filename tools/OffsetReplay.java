import java.nio.*;
import java.nio.file.*;
import org.plutodroid.Decimator;

// Resample a 250 kS/s CU8 recording to the Pluto RX rate, then shift the complex carrier.
class OffsetReplay {
    public static void main(String[] args) throws Exception {
        byte[] iq = Files.readAllBytes(Path.of(args[0]));
        int rate = Integer.parseInt(args[1]);
        int offset = Integer.parseInt(args[2]);
        int m = rate / 250000;
        // The recording itself is not centered. Estimate its carrier from lag-one autocorrelation.
        double dot = 0, cross = 0;
        for (int t=2;t<iq.length;t+=2) {
            double x = (iq[t-2]&255)-127.5, y = (iq[t-1]&255)-127.5;
            double i = (iq[t]&255)-127.5, j = (iq[t+1]&255)-127.5;
            dot += x*i+y*j;
            cross += x*j-y*i;
        }
        double carrier = Math.atan2(cross,dot)*250000/(2*Math.PI);
        var raw = ByteBuffer.allocate(iq.length*2*m).order(ByteOrder.LITTLE_ENDIAN);
        for (int n=0;n<iq.length/2*m;n++) {
            int p = (n/m)*2, q = Math.min(iq.length-2,p+2);
            double a = (double)(n%m)/m;
            double i = (1-a)*(iq[p]&255) + a*(iq[q]&255) - 127.5;
            double j = (1-a)*(iq[p+1]&255) + a*(iq[q+1]&255) - 127.5;
            double phase = 2*Math.PI*(offset-carrier)*n/rate;
            double c = Math.cos(phase), s = Math.sin(phase);
            raw.putShort((short)Math.round(10*(i*c-j*s)));
            raw.putShort((short)Math.round(10*(i*s+j*c)));
        }
        if(args.length>4) Files.write(Path.of(args[4]),raw.array());
        for(int output : new int[]{250000,500000,1000000,2000000}) {
            if (rate % output != 0) continue;
            byte[] data = new Decimator(rate,output).convert(raw.array());
            Files.write(Path.of(args[3],output+".cs16"),data);
        }
    }
}
