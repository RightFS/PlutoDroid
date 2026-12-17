package org.plutodroid

import android.content.Context
import android.util.Log
import java.io.Closeable
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.*

// Pluto le:S12/16, 500 kS/s or 2.5 MS/s -> signed little-endian CS16, 250 kS/s through 2 MS/s.
// Windowed sinc lowpass, carrying both filter state and phase across USB reads.
class Decimator @JvmOverloads constructor(rate: Int, outputRate: Int = 250000) {
    init {
        require(outputRate in listOf(250000,500000,1000000,2000000))
        require(rate >= outputRate && rate % outputRate == 0)
    }
    private val factor = rate / outputRate
    private val cutoff = if (factor == 1) 0.90 else 0.8 / factor
    // No decimation at the FPGA output rate. A shorter transition filter keeps up with wide modes.
    private val delay = if (factor == 1) 16 else 50
    private val taps = DoubleArray(delay * 2 + 1) { i ->
        val x = i - delay
        val sinc = if (x == 0) cutoff else sin(PI * cutoff * x) / (PI * x)
        sinc * (0.54 - 0.46 * cos(PI * i / delay))
    }.let { a -> val sum = a.sum(); IntArray(a.size) { (a[it] / sum * 32768).roundToInt() } }
    private val ring = IntArray(256)
    private var index = 0
    private var phase = 0
    @JvmOverloads fun convert(raw: ByteArray, plutoFormat: Boolean = false): ByteArray {
        val shift = if (plutoFormat) 15 else 11
        val limit = if (plutoFormat) 2048 else 32768
        val out = ByteArray(raw.size / factor + 4)
        var n = 0
        for (p in raw.indices step 4) {
            for (k in 0..1) {
                val j = p + 2*k
                val sample = (raw[j].toInt() and 255) or (raw[j+1].toInt() shl 8)
                ring[index + k] = (sample shl 20) shr 20
            }
            index = (index + 2) and 255
            if (++phase != factor) continue
            phase = 0
            var i = 0
            var q = 0
            for (t in taps.indices) {
                val j = (index - 2 - 2*t) and 255
                i += ring[j] * taps[t]
                q += ring[j+1] * taps[t]
            }
            val re = (i shr shift).coerceIn(-limit,limit-1)
            val im = (q shr shift).coerceIn(-limit,limit-1)
            out[n++] = re.toByte()
            out[n++] = (re shr 8).toByte()
            out[n++] = im.toByte()
            out[n++] = (im shr 8).toByte()
        }
        return out.copyOf(n)
    }
}

class Decoder(context: Context, format: String, freq: Long, protocol: Int?, sampleRate: Int, emit: (String) -> Unit) : Closeable {
    private val process = ProcessBuilder(buildList {
        add(context.applicationInfo.nativeLibraryDir + "/librtl433.so")
        addAll(listOf("-r", "$format:-", "-s", sampleRate.toString(), "-f", freq.toString(), "-F", "json", "-C", "si", "-M", "level", "-M", "time:rel"))
        if (protocol != null) addAll(listOf("-R", protocol.toString()))
    }).start()
    val input = process.outputStream
    private val output = thread {
        process.inputStream.bufferedReader().useLines { lines ->
            lines.filter { it.startsWith("{") }.forEach(emit)
        }
    }
    private val errors = StringBuilder()
    private val log = thread {
        process.errorStream.bufferedReader().forEachLine {
            Log.d("rtl433", it)
            if (errors.length < 512) errors.appendLine(it)
        }
    }
    override fun close() {
        try {
            input.close()
            check(process.waitFor(5, TimeUnit.SECONDS)) { "解码器退出超时" }
            output.join()
            log.join()
            check(process.exitValue() == 0) { errors.toString() }
        } finally { process.destroyForcibly() }
    }
}
