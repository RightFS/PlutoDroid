package org.plutodroid

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import kotlin.math.min

data class Node(val name: String, val id: String, val attrs: MutableList<String> = mutableListOf(),
                val formats: MutableMap<Int, String> = mutableMapOf())

// IIOD text protocol over the first USB endpoint pair. Reads may cross USB packet boundaries.
class Iio(private val bus: Transport) {
    private val buffer = ByteArray(if (bus is DirectUsb) 16384 else 132096)
    private var pos = 0
    private var end = 0
    private fun fill() {
        if (pos == end) {
            pos = 0
            end = bus.receive(buffer)
            check(end > 0) { "USB 读取超时或已断开" }
        }
    }
    private fun line(): String = buildString {
        while (true) {
            fill()
            val c = buffer[pos++].toInt().toChar()
            if (c == '\n') break
            require(length < 256)
            append(c)
        }
    }.trim()
    private fun bytes(n: Int): ByteArray {
        require(n in 0..2000000)
        val data = ByteArray(n)
        readInto(data,0,n)
        return data
    }
    private fun readInto(data: ByteArray, start: Int, length: Int) {
        val n = start + length
        var off = start
        while (off < n) {
            fill()
            val count = min(n - off, end - pos)
            buffer.copyInto(data, off, pos, pos + count)
            pos += count
            off += count
        }
    }
    private fun number(): Int = line().toInt().also { check(it >= 0) { "IIO 错误 $it" } }
    private fun send(cmd: String) {
        require(!cmd.contains('\n') && !cmd.contains('\r'))
        bus.send((cmd + "\r\n").toByteArray())
    }
    private fun text(cmd: String): String {
        send(cmd)
        val value = bytes(number()).decodeToString()
        check(line().isEmpty())
        return value.trim { it <= ' ' }
    }
    val nodes = mutableListOf<Node>()
    val info = linkedMapOf<String,String>()
    init {
        val parser = Xml.newPullParser()
        val xml = text("PRINT")
        val start = xml.indexOf("<context ")
        check(start >= 0) { "无效的 IIO 设备树" }
        parser.setInput(StringReader(xml.substring(start)))
        fun attr(key: String) = parser.getAttributeValue(null, key).orEmpty()
        var channel = ""
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType == XmlPullParser.END_TAG && parser.name == "channel") channel = ""
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "context" -> {
                    info["系统"] = attr("description")
                    info["IIO"] = attr("version-git")
                }
                "context-attribute" -> info[attr("name")] = attr("value")
                "device" -> nodes.add(Node(attr("name"), attr("id")))
                "channel" -> channel = attr("type").uppercase() + " " + attr("id") + " "
                "attribute" -> nodes.last().attrs.add(channel + attr("name"))
                "scan-element" -> nodes.last().formats[attr("index").toInt()] = attr("format")
            }
        }
    }
    fun read(node: Node, attr: String) = text("READ ${node.id} $attr")
    private fun write(node: Node, attr: String, value: String) {
        val raw = value.toByteArray()
        send("WRITE ${node.id} $attr ${raw.size}")
        bus.send(raw)
        check(number() == raw.size)
    }
    private val loAttr = "OUTPUT altvoltage0 frequency"
    fun rxLimits(): LongRange {
        val phy = nodes.first { it.name == "ad9361-phy" }
        return frequencyLimits(read(phy, "${loAttr}_available"))
    }

    fun stream(frequency: Long?, gain: Int?, decodeRate: Int = 250000, block: (ByteArray, Int) -> Boolean) =
        receive(frequency, gain, decodeRate, null) { data, rate, _, _ -> block(data, rate) }

    fun sweep(plan: SweepPlan, block: (ByteArray, Int, Long) -> Boolean) =
        receive(plan.centers.first(), null, plan.rate, plan) { data, _, step, actual -> block(data, step, actual) }

    private fun receive(frequency: Long?, gain: Int?, decodeRate: Int, sweep: SweepPlan?,
                        block: (ByteArray, Int, Int, Long) -> Boolean) {
        val phy = nodes.first { it.name == "ad9361-phy" }
        val rx = nodes.first { it.name == "cf-ad9361-lpc" }
        check((0..1).all { rx.formats[it] == "le:S12/16>>0" }) { "未支持的采样格式 ${rx.formats}" }
        val rateAttr = "INPUT voltage0 sampling_frequency"
        val restore = linkedMapOf<String,String>()
        val originalRate = read(phy, rateAttr).toInt()
        val originalRx = read(rx, rateAttr).toInt()
        val supportsDiv8 = frequency != null && "${rateAttr}_available" in rx.attrs &&
            (originalRate / 8).toString() in read(rx, "${rateAttr}_available").split(' ')
        // The optional FPGA divide-by-eight stage reduces USB traffic before software filtering.
        val streamRate = when {
            frequency == null -> originalRx
            sweep != null -> sweep.rate
            supportsDiv8 -> maxOf(500000, decodeRate)
            decodeRate <= 500000 -> 2500000
            decodeRate == 1000000 -> 3000000
            else -> 4000000
        }
        fun readTuned(target: Long): Long {
            val actual = read(phy,loAttr).toLong()
            check(kotlin.math.abs(actual-target) <= 100) { "调谐异常 · 目标 $target Hz，实际 $actual Hz" }
            return actual
        }
        var actual = 0L
        var restoreDivider = false
        fun set(attr: String, value: String) {
            val old = read(phy, attr).substringBefore(' ')
            if (old != value) {
                restore[attr] = old
                write(phy, attr, value)
            }
        }
        try {
            if (frequency != null) {
                if (sweep != null) restore[loAttr] = read(phy, loAttr)
                set(loAttr, frequency.toString())
                val phyRate = if (sweep == null && supportsDiv8) streamRate * 8 else streamRate
                set(rateAttr, phyRate.toString())
                if (read(rx, rateAttr).toInt() != streamRate) {
                    restoreDivider = true
                    write(rx, rateAttr, streamRate.toString())
                }
                set("INPUT voltage0 rf_bandwidth", if (sweep != null) streamRate.toString() else maxOf(1000000,decodeRate*2).toString())
                set("INPUT voltage0 gain_control_mode", if (gain == null) "slow_attack" else "manual")
                if (gain != null) set("INPUT voltage0 hardwaregain", gain.toString())
                actual = readTuned(frequency)
            }
            val rate = read(rx, rateAttr).toInt()
            check(rate == streamRate) { "需要 $streamRate S/s，设备实际返回 $rate S/s" }
            val count = sweep?.centers?.size ?: 1
            var step = 0
            var more: Boolean
            do {
                if (step != 0) {
                    val target = sweep!!.centers[step % count]
                    write(phy, loAttr, target.toString())
                    actual = readTuned(target)
                }
                // Reopen after each retune to avoid attributing queued IQ to the next window.
                send("OPEN ${rx.id} 32768 00000003")
                number()
                try {
                    do {
                        more = block(readBlock(rx), rate, step, actual)
                    } while (more && count == 1)
                } finally {
                    send("CLOSE ${rx.id}")
                    number()
                }
                step++
            } while (more)
        } finally {
            val ordered = restore.entries.reversed().sortedBy { if (it.key.endsWith("rf_bandwidth")) 1 else 0 }
            val failed = ordered.filter { (key, value) ->
                runCatching { write(phy, key, value)
                    if (key == loAttr) readTuned(value.toLong()) else check(read(phy,key).substringBefore(' ') == value)
                }.isFailure
            }
            val rxRestored = !restoreDivider || runCatching {
                write(rx, rateAttr, originalRx.toString())
                check(read(rx,rateAttr).toInt() == originalRx)
            }.isSuccess
            check(rxRestored) { "FPGA 采样率恢复失败" }
            check(failed.isEmpty()) { "恢复失败 ${failed.map { it.key }}" }
        }
    }

    private fun readBlock(rx: Node): ByteArray {
        send("READBUF ${rx.id} 131072")
        val data = ByteArray(131072)
        var offset = 0
        while (offset < data.size) {
            val n = number()
            require(n in 1..(data.size-offset) && n % 4 == 0)
            if (offset == 0) check(line() == "00000003")
            readInto(data,offset,n)
            offset += n
        }
        return data
    }
}
