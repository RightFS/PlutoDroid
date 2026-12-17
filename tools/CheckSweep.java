import org.plutodroid.*;
import java.util.*;
import kotlin.ranges.LongRange;

class CheckSweep {
    static final LongRange limits = SweepKt.frequencyLimits("[70000000 1 6000000000]");
    static void verify(Band band) {
        var plan = new SweepPlan(band,limits);
        var centers = plan.getCenters();
        long half = plan.getHalf(), last = -1;
        for (long lo : centers) {
            if (!limits.contains(lo) || (last>0 && (lo<=last || lo-last>=half)))
                throw new AssertionError("Window gap "+band);
            if (lo>=band.getLow() && lo<=band.getHigh() &&
                centers.stream().noneMatch(other -> Math.abs(other-lo)>15000 && Math.abs(other-lo)<half))
                throw new AssertionError("DC blind spot "+band);
            last=lo;
        }
        if(centers.get(0)-half>band.getLow() || last+half<band.getHigh())
            throw new AssertionError("Incomplete edges "+band);
    }
    public static void main(String[] args) {
        if(limits.getFirst()!=70000000L || limits.getLast()!=6000000000L) throw new AssertionError();
        long start=limits.getFirst();
        for(Band band:SweepKt.sections(limits)){
            if(band.getLow()!=start) throw new AssertionError();
            verify(band);
            start=band.getHigh();
        }
        if(start!=limits.getLast()) throw new AssertionError();
        for(Band b:SweepKt.getQuickBands()) verify(b);
        verify(new Band("Full",limits.getFirst(),limits.getLast()));
        verify(new Band("Low",70000000L,70010000L));
        verify(new Band("High",5999990000L,6000000000L));
        System.out.println("PASS full, segments, presets and both tuning edges");
    }
}
