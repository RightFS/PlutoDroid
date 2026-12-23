package org.plutodroid

import kotlin.math.*

data class Peak(val hz: Long, val aboveNoise: Int, val tick: Long)

// Complex FFT. Keep the USB block boundary independent of the analysis frame.
class Finder @JvmOverloads constructor(private var lo: Long, private val threshold: Int,
    private val rate: Int = RATE, private val bounds: LongRange = 0L..Long.MAX_VALUE,
    private var background: DoubleArray? = DoubleArray(2048), private var warmup: Int = 800) {
    companion object {
        const val RATE = 2500000
        const val SPAN = 2000000
        private const val N = 2048
        private const val LIMIT = N * (SPAN / 2) / RATE
        fun baseline() = DoubleArray(N)
    }
    private val re = DoubleArray(N)
    private val im = DoubleArray(N)
    private val window = DoubleArray(N) { 0.5 - 0.5*cos(2*PI*it/N) }
    private val fft = ComplexFft(N)
    private val reversed = IntArray(N) { Integer.reverse(it) ushr (32 - N.countTrailingZeroBits()) }
    private val powers = DoubleArray(N)
    private val found = HashMap<Int,Peak>()
    fun retune(center: Long, baseline: DoubleArray?, calibrationFrames: Int) {
        lo = center
        background = baseline
        warmup = calibrationFrames
        lastSeen.fill(-100)
        frames = 0
        used = 0
        found.clear()
        display.fill(0f)
        strongest = null
    }
    fun takePeaks() = found.values.toList().also { found.clear() }
    private val lastSeen = LongArray(N) { -100 }
    private val display = FloatArray(300)
    private val minRatio = 10.0.pow(threshold / 10.0)
    private var used = 0
    private var frames = 0L
    val ready get() = frames > warmup
    var strongest: Peak? = null
        private set

    @JvmOverloads fun feed(data: ByteArray, offset: Int = 0) {
        require(data.size % 4 == 0)
        for (p in offset until data.size step 4) {
            val i = (data[p].toInt() and 255) or (data[p+1].toInt() shl 8)
            val q = (data[p+2].toInt() and 255) or (data[p+3].toInt() shl 8)
            val j = reversed[used]
            re[j] = ((i shl 20) shr 20) * window[used]
            im[j] = ((q shl 20) shr 20) * window[used]
            if (++used == N) {
                used = 0
                analyze()
            }
        }
    }

    private fun analyze() {
        fft.transform(re,im)
        frames++
        // Two passes give a trimmed estimate without sorting or allocating per frame.
        var sum = 0.0
        for (j in 0 until N) {
            powers[j] = re[j]*re[j] + im[j]*im[j]
            if (j in 3..N-3) sum += powers[j]
        }
        val cap = 3*sum/N
        sum = 0.0
        for (v in powers) sum += min(v, cap)
        val floor = max(1.0, sum/N)
        val base = background
        for (k in -LIMIT..LIMIT) {
            if (abs(k) <= 2) continue // LO leakage
            val j = k and (N-1)
            val v = powers[j]
            if (!ready) {
                if (base != null) base[j] += v / warmup
                continue
            }
            val ratio = v / floor
            val binHz = lo+k.toLong()*rate/N
            if (binHz in bounds) {
                val column = if (bounds.last == Long.MAX_VALUE) (k+LIMIT)*display.size/(2*LIMIT+1)
                    else ((binHz-bounds.first)*display.size/(bounds.last-bounds.first)).toInt().coerceIn(display.indices)
                if (ratio > display[column]) display[column] = ratio.toFloat()
            }
            if (ratio <= minRatio || (base != null && v <= 8*base[j]) ||
                v < powers[j-1] || v <= powers[j+1]) continue
            val repeated = frames - maxOf(lastSeen[j-1], lastSeen[j], lastSeen[j+1]) <= 30
            lastSeen[j] = frames
            if (!repeated) continue
            val db = (10*log10(ratio)).roundToInt()
            if (db <= (found[j]?.aboveNoise ?: 0)) continue
            val a = ln(max(1.0,powers[j-1]))
            val b = ln(max(1.0,v))
            val c = ln(max(1.0,powers[j+1]))
            val shift = (0.5*(a-c)/(a-2*b+c)).coerceIn(-0.5,0.5)
            val hz = lo+((k+shift)*rate/N).roundToLong()
            if (hz !in bounds) continue
            val peak = Peak(hz,db,frames*N*1000/rate)
            found[j] = peak
            if (db > (strongest?.aboveNoise ?: 0)) strongest = peak
        }
    }

    fun takeSpectrum(): List<Float> {
        val result = display.map { 10*log10(max(1f,it)) }
        display.fill(0f)
        strongest = null
        return result
    }
}

// In-place radix-2 FFT. Input must already be in bit-reversed order.
class ComplexFft(private val N:Int) {
    private val cosTable = DoubleArray(N/2) { cos(2*PI*it/N) }
    private val sinTable = DoubleArray(N/2) { -sin(2*PI*it/N) }
    fun transform(re:DoubleArray,im:DoubleArray) {
        var half = 1
        while (half < N) {
            val step = N / (2*half)
            var start = 0
            while (start < N) {
                for (k in 0 until half) {
                    val a = start + k
                    val b = a + half
                    val c = cosTable[k*step]
                    val s = sinTable[k*step]
                    val x = re[b]*c - im[b]*s
                    val y = re[b]*s + im[b]*c
                    re[b] = re[a]-x
                    im[b] = im[a]-y
                    re[a] += x
                    im[a] += y
                }
                start += 2*half
            }
            half *= 2
        }
    }
}
