package org.plutodroid

import kotlin.math.*

const val MHZ = 1000000L
data class Band(val label: String, val low: Long, val high: Long) {
    val width get() = high-low
    fun clip(limits: LongRange): Band {
        val result = copy(low=max(low,limits.first), high=min(high,limits.last))
        require(result.width > 0) { "频段不在当前设备的接收范围内" }
        return result
    }
}

fun frequencyLimits(value: String): LongRange {
    val range = Regex("""\[\s*(\d+)\s+(\d+)\s+(\d+)\s*]""").matchEntire(value.trim())
        ?: error("固件未提供连续 RX 调谐范围，请检查 frequency_available")
    val (start,step,end) = range.destructured
    val low = start.toLong()
    val high = end.toLong()
    require(low >= 0 && step.toLong() > 0 && high-low >= MHZ && high <= 100000*MHZ)
    return low..high
}

val quickBands = listOf(
    Band("433 快速",433500000,434350000), Band("315 快速",314600000,315400000),
    Band("433 原窗口",432850000,434850000), Band("433 周边",420*MHZ,450*MHZ), Band("433 宽扫",430*MHZ,440*MHZ),
    Band("315",310*MHZ,320*MHZ), Band("300",295*MHZ,305*MHZ),
    Band("330",325*MHZ,335*MHZ), Band("345",340*MHZ,350*MHZ),
    Band("390",380*MHZ,400*MHZ), Band("418",410*MHZ,425*MHZ),
    Band("470",460*MHZ,480*MHZ), Band("868",860*MHZ,880*MHZ),
    Band("915",900*MHZ,930*MHZ),
    Band("868 快速",867800000,868600000), Band("915 快速",914600000,915400000), Band("2.4 GHz",2400*MHZ,2500*MHZ),
    Band("5.8 GHz",5700*MHZ,5900*MHZ)
)

// Adjacent sections meet at their endpoints, including any nonstandard firmware limits.
fun sections(limits: LongRange): List<Band> {
    val cuts = listOf(100,200,300,350,400,450,500,700,800,900,1000,1500,2000,2500,3000,4000,5000,6000)
        .map { it*MHZ }.filter { it>limits.first && it<limits.last }
    return (listOf(limits.first)+cuts+limits.last).zipWithNext { a,b -> Band("分段",a,b) }
}

class SweepPlan(request: Band, val limits: LongRange) {
    val band = request.clip(limits)
    val rate = if (band.width > 24*MHZ) 10000000 else Finder.RATE
    val half = rate*2L/5
    val centers: List<Long>
    init {
        // A narrow target fits on one side of the LO. Avoid its DC notch.
        val guard = 50000L
        val below = band.low - guard
        val above = band.high + guard
        if (band.width <= half-2*guard && (below in limits || above in limits)) {
            centers = listOf(if (below in limits) below else above)
        } else {
            // Keep steps smaller than a half-window so each LO is covered by its neighbour.
            val pad = min(half*4/5,band.width/4)
            val from = band.low+pad
            val to = band.high-pad
            val steps = max(1,ceil((to-from)/(half*0.9)).toInt())
            centers = List(steps+1) { from+(to-from)*it/steps }
        }
    }
}

class SweepResults(private val plan: SweepPlan) {
    private val trace = FloatArray(300)
    private val best = FloatArray(300)
    private val hits = mutableListOf<Peak>()
    var latest: Peak? = null
        private set
    fun add(detector: Finder, tick: Long) {
        val bins = detector.takeSpectrum()
        for ((i,db) in bins.withIndex()) {
            trace[i] = max(trace[i],db)
            best[i] = max(best[i],db)
        }
        val found = detector.takePeaks().sortedByDescending { it.aboveNoise }
        latest = found.firstOrNull()?.copy(tick=tick) ?: latest
        for (peak in found.take(12)) {
            val old = hits.indexOfFirst { abs(it.hz-peak.hz) < plan.rate/200 }
            if (old < 0) hits.add(peak.copy(tick=tick))
            else hits[old] = (if (hits[old].aboveNoise > peak.aboveNoise) hits[old] else peak).copy(tick=tick)
        }
        hits.sortByDescending { it.aboveNoise }
        if (hits.size > 100) hits.subList(100,hits.size).clear()
    }
    fun current() = trace.toList()
    fun held() = best.toList()
    fun peaks() = hits.toList()
    fun resetTrace() = trace.fill(0f)
}
