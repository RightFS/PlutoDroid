import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.plutodroid.Decimator;

/** Check actual compiled Kotlin DSP for signed samples, I/Q order and USB chunk boundaries. */
class CheckDecimator {
    static void check(int rate, int tone) {
        int factor = rate / 250000;
        var raw = ByteBuffer.allocate(4 * factor * 4096).order(ByteOrder.LITTLE_ENDIAN);
        for (int j = 0; raw.hasRemaining(); j++) {
            double phase = 2 * Math.PI * tone * j / rate;
            raw.putShort((short) Math.round(1000 * Math.cos(phase)));
            raw.putShort((short) Math.round(1000 * Math.sin(phase)));
        }
        byte[] once = new Decimator(rate).convert(raw.array());
        if (once.length != 4 * 4096) throw new AssertionError("sample count");
        var split = new Decimator(rate);
        var output = new ByteArrayOutputStream();
        for (int k=0; k<raw.capacity(); k+=4*257)
            output.writeBytes(split.convert(Arrays.copyOfRange(raw.array(), k, Math.min(k+4*257,raw.capacity()))));
        if (!Arrays.equals(output.toByteArray(),once)) throw new AssertionError("chunk discontinuity");
        var data = ByteBuffer.wrap(once).order(ByteOrder.LITTLE_ENDIAN);
        for (int j=1; data.hasRemaining(); j++) {
            int i = data.getShort(), q = data.getShort();
            if (j < 100) continue;
            double phase = 2 * Math.PI * tone * (j*factor-1-50) / rate;
            double expected = tone < 100000 ? 16000 : 0;
            if (Math.hypot(i-expected*Math.cos(phase),q-expected*Math.sin(phase)) > 350)
                throw new AssertionError("tone "+tone+" at "+rate+" sample "+j);
        }
        System.out.println("PASS "+rate+" S/s, "+tone+" Hz");
    }
    public static void main(String[] args) {
        for (int rate : new int[]{500000,2500000})
            for (int tone : new int[]{0,30000,200000}) check(rate,tone);
    }
}
