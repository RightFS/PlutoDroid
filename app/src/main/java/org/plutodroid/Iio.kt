package org.plutodroid

import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.StringReader
import kotlin.math.min

data class Node(val name: String, val id: String, val attrs: MutableList<String> = mutableListOf(),
                val formats: MutableMap<Int, String> = mutableMapOf())

// IIOD text protocol over the first USB endpoint pair. Reads may cross USB packet boundaries.
class Iio(private val bus: Transport,val rf:RfState,var tool:RfTool?) : TxPort {
    private val buffer = ByteArray(if (bus is DirectUsb) 16384 else 132096)
    private var pos = 0
    private var end = 0
    private fun fill() {
        if (pos == end) {
            pos = 0
            end = bus.receive(buffer)
            check(end > 0) { "IIO 读取超时或已断开" }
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
    override fun attr(node: Node, path: String) = read(node,path)
    override fun setAttr(node: Node, path: String, value: String) = write(node,path,value)
    override fun command(line: String): Int {
        send(line)
        return number()
    }
    override fun sendIq(data: ByteArray) {
        // The Android bulk endpoint and the debug bridge both support 16 KiB transfers.
        for (off in data.indices step 16384)
            bus.send(data.copyOfRange(off,min(off+16384,data.size)))
        number()
    }

    private val loAttr = "OUTPUT altvoltage0 frequency"
    fun rxLimits(): LongRange {
        val phy = nodes.first { it.name == "ad9361-phy" }
        return frequencyLimits(read(phy, "${loAttr}_available"))
    }

    fun readRf() {
        val phy=nodes.first { it.name=="ad9361-phy" }
        rf.caps=RfCaps(gainRange(phy,RX_GAIN),gainRange(phy,TX_GAIN),
            gainModes.keys.intersect(attr(phy,"${RX_MODE}_available").split(' ').toSet()).toList(),attr(phy,loAttr).toLong())
        rf.rx=Readback(attr(phy,RX_MODE),readGain(phy,RX_GAIN))
        rf.tx=readGain(phy,TX_GAIN)
    }

    fun stream(frequency: Long?, decodeRate: Int = 250000, block: (ByteArray, Int) -> Boolean) =
        receive(frequency, decodeRate, null) { data, rate, _, _ -> block(data, rate) }

    fun raw(hz:Long,rate:Int,block:(ByteArray,Int,Long)->Boolean) =
        receive(hz,rate,null,rawMode=true) { data,input,_,actual -> block(data,input,actual) }

    fun sweep(plan: SweepPlan, block: (ByteArray, Int, Long) -> Boolean) =
        receive(plan.centers.first(), plan.rate, plan) { data, _, step, actual -> block(data, step, actual) }

    fun scanFm(channels: List<Long>, block: (ByteArray, Int, Int) -> Boolean) =
        receive(channels.first(),500000,null,channels) { data, rate, index, _ ->
            block(data,rate,index) && index < channels.lastIndex
        }

    fun monitor(channels:List<Long>,hold:()->Boolean,block:(ByteArray,Int,Int,Long)->Boolean) =
        receive(channels.first(),500000,null,channels,hold=hold,block=block)

    private fun receive(frequency: Long?, decodeRate: Int, sweep: SweepPlan?,
                        centers: List<Long>? = sweep?.centers,
                        rawMode:Boolean = false,
                        hold:()->Boolean={false},
                        block: (ByteArray, Int, Int, Long) -> Boolean) {
        val phy = nodes.first { it.name == "ad9361-phy" }
        val selected=checkNotNull(tool)
        readRf()
        val initial=checkNotNull(rf.rx)
        val meter=ClipMeter()
        var applied:RfProfile?=null
        var poll=0L
        var changed=false
        fun applyProfile(hz:Long) {
            val profile=rf[selected]
            val settings=if(profile.mode=="keep" && changed) profile.copy(mode=initial.mode,rx=initial.gain) else profile
            if(settings.mode!="keep") changed=true
            rf.caps=rf.caps.copy(rx=gainRange(phy,RX_GAIN),hz=hz)
            rf.rx=applyRx(phy,settings,rf.caps)
            applied=profile
        }
        rf.current=selected
        rf.transmitting=false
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
            rawMode && decodeRate>=4000000 -> decodeRate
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
                if (centers != null) restore[loAttr] = read(phy, loAttr)
                set(loAttr, frequency.toString())
                val phyRate = if (sweep == null && supportsDiv8 && !(rawMode && decodeRate>=4000000)) streamRate * 8 else streamRate
                set(rateAttr, phyRate.toString())
                if (read(rx, rateAttr).toInt() != streamRate) {
                    restoreDivider = true
                    write(rx, rateAttr, streamRate.toString())
                }
                val bandwidth=when {
                    selected==RfTool.TV -> 8000000
                    sweep!=null -> streamRate
                    else -> maxOf(1000000,decodeRate*2)
                }
                set("INPUT voltage0 rf_bandwidth",bandwidth.toString())
                actual = readTuned(frequency)
            }
            if(frequency==null) actual=rf.caps.hz
            applyProfile(actual)
            val rate = read(rx, rateAttr).toInt()
            check(rate == streamRate) { "需要 $streamRate S/s，设备实际返回 $rate S/s" }
            val count = centers?.size ?: 1
            var step = 0
            var more: Boolean
            do {
                if (step != 0) {
                    val target = centers!![step % count]
                    write(phy, loAttr, target.toString())
                    actual = readTuned(target)
                    if(rf[selected].mode=="manual") {
                        val range=gainRange(phy,RX_GAIN)
                        val current=rf[selected]
                        val target=range.snap(current.rx)
                        if(readGain(phy,RX_GAIN)!=target) {
                            setAttr(phy,RX_GAIN,dbText(target))
                            check(readGain(phy,RX_GAIN)==target) { "调谐后增益读回不一致" }
                        }
                        rf.caps=rf.caps.copy(rx=range,hz=actual)
                        rf.rx=Readback("manual",target,!range.accepts(current.rx))
                    }
                }
                // Reopen after each retune to avoid attributing queued IQ to the next window.
                send("OPEN ${rx.id} 32768 00000003")
                number()
                try {
                    do {
                        val data=readBlock(rx)
                        meter.feed(data)
                        val now=android.os.SystemClock.elapsedRealtime()
                        if(now>=poll) {
                            poll=now+650
                            rf.meter=meter.take()
                            rf.rx=checkNotNull(rf.rx).copy(gain=readGain(phy,RX_GAIN))
                            if(actual!=rf.caps.hz) rf.caps=rf.caps.copy(rx=gainRange(phy,RX_GAIN),hz=actual)
                        }
                        more = block(data, rate, step, actual)
                        if(more && applied!=rf[selected]) applyProfile(actual)
                    } while (more && (count == 1 || hold()))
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
            // Restore gain only after the original LO is back, since the table depends on frequency.
            if(changed) {
                if(attr(phy,RX_MODE)!=initial.mode) setAttr(phy,RX_MODE,initial.mode)
                check(attr(phy,RX_MODE)==initial.mode) { "恢复 RX 增益模式失败" }
                if(initial.mode=="manual") {
                    setAttr(phy,RX_GAIN,dbText(initial.gain))
                    check(readGain(phy,RX_GAIN)==initial.gain) { "恢复 RX 增益失败" }
                }
            }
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
