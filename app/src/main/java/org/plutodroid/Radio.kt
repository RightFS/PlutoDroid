package org.plutodroid

import android.app.Application
import android.net.Uri
import android.os.SystemClock.elapsedRealtime
import android.util.Log
import androidx.compose.runtime.*
import androidx.lifecycle.AndroidViewModel
import org.json.JSONObject
import kotlin.concurrent.thread

data class Event(val seq: Int, val raw: String) {
    val json = JSONObject(raw)
    val model = json.optString("model", "未知型号")
    val key = if (json.has("id")) listOf(model,json.optString("id"),json.optString("channel")).joinToString("/")
        else "#$seq"
}

class Radio(val app: Application) : AndroidViewModel(app) {
    var page by mutableIntStateOf(0)
    var owner by mutableIntStateOf(0)
    var busy by mutableStateOf(false)
    var status by mutableStateOf("")
    var metrics by mutableStateOf("")
    var source by mutableStateOf("")
    var nodes by mutableStateOf(emptyList<Node>())
    var details by mutableStateOf(emptyMap<String,String>())
    var values by mutableStateOf(emptyMap<String,String>())
    var events by mutableStateOf(emptyList<Event>())
    var count by mutableIntStateOf(0)
    var frequency by mutableStateOf("433.92")
    var liveRate by mutableIntStateOf(500000)
    var gain by mutableStateOf("")
    var protocol by mutableStateOf("")
    @Volatile var stop = false

    private fun runTask(action: () -> Unit) {
        if (busy) return
        owner = page
        metrics = ""
        source = ""
        busy = true
        stop = false
        status = "正在连接…"
        thread {
            try {
                action()
                if (stop) status = "已停止"
            } catch (e: Exception) {
                status = "操作失败 · " + (e.message ?: e.javaClass.simpleName)
                Log.e("PlutoDroid", status, e)
            } finally {
                busy = false
            }
        }
    }
    private fun hardware(action: (Iio) -> Unit) {
        app.connect().use { bus ->
            val iio = Iio(bus)
            nodes = iio.nodes
            details = buildMap {
                putAll(iio.info)
                app.pluto()?.let { dev ->
                    put("USB VID:PID", "%04x:%04x".format(dev.vendorId,dev.productId))
                    for (n in 0 until dev.interfaceCount) {
                        val iface = dev.getInterface(n)
                        put("USB ${iface.id}", "${iface.name.orEmpty()} · ${iface.endpointCount} endpoints")
                    }
                }
                for (node in nodes) if (node.formats.isNotEmpty())
                    put(node.name + " · scan", node.formats.toString())
            }
            source = if (bus is DirectUsb) "USB 直连" else "Mac 调试桥"
            action(iio)
        }
    }
    fun inspect(selected: Node? = null) = runTask {
        values = emptyMap()
        hardware { iio ->
            if (selected != null) {
                val node = iio.nodes.first { it.name == selected.name && it.id == selected.id }
                val result = linkedMapOf<String,String>()
                for (attr in node.attrs) {
                    if (stop) break
                    status = "读取属性 · ${result.size} / ${node.attrs.size}"
                    result[attr] = try { iio.read(node, attr) } catch (e: IllegalStateException) {
                        if (e.message?.startsWith("IIO 错误") != true) throw e
                        e.message.orEmpty()
                    }
                }
                values = result
            }
            status = if (selected == null) "已读取 ${nodes.size} 个 IIO 设备"
            else "${selected.name} · ${values.size} 个属性"
        }
    }
    fun test() = runTask {
        metrics = ""
        hardware { iio ->
            val phy = nodes.first { it.name == "ad9361-phy" }
            val lo = iio.read(phy, "OUTPUT altvoltage0 frequency")
            status = "IIO 正常 · RX $lo Hz"
            var bytes = 0L
            var zero = 0L
            var clipped = 0L
            val start = elapsedRealtime()
            var configured = 0
            iio.stream(null, null) { data, rate ->
                configured = rate
                for (p in data.indices step 2) {
                    val v = (data[p].toInt() and 255) or (data[p+1].toInt() shl 8)
                    if (v == 0) zero++
                    if (v == 2047 || v == -2048) clipped++
                }
                bytes += data.size
                val ms = (elapsedRealtime() - start).coerceAtLeast(1)
                metrics = "%.1f / 10 s   ·   %.2f MB/s\n配置 %.3f MS/s   ·   实测 %.3f MS/s\n零值 %.2f%%   ·   削顶 %.2f%%".format(
                    ms/1e3,bytes/ms/1e3,rate/1e6,bytes/ms/4e3,200.0*zero/bytes,200.0*clipped/bytes)
                !stop && ms < 10000
            }
            status = if (zero == bytes/2) "警告 · 样本全零" else if (bytes/4 < configured*9L) "采集完成 · 吞吐低于配置速率" else "采集完成 · ${bytes/4} 个 IQ 样本"
        }
    }
    fun decode(uri: Uri? = null, format: String = "cs16") = runTask {
        val freq = frequency.toBigDecimal().movePointRight(6).longValueExact()
        require(freq in 1..6000000000L) { "频率超出范围" }
        val manual = gain.takeIf { it.isNotBlank() }?.toInt()
        val proto = protocol.takeIf { it.isNotBlank() }?.toInt()
        require(proto == null || proto > 0) { "协议编号应为正整数" }
        events = emptyList()
        count = 0
        metrics = ""
        val sampleRate = if (uri == null) liveRate else 250000
        Decoder(app, format, freq, proto, sampleRate) { line ->
            runCatching {
                val event = Event(count + 1, line)
                events = listOf(event) + events.take(4999)
                count++
            }.onFailure { Log.e("PlutoDroid", "JSON", it) }
        }.use { decoder ->
            if (uri != null) {
                source = "文件回放 · $format"
                status = "解码中"
                checkNotNull(app.contentResolver.openInputStream(uri)).use { input ->
                    val buf = ByteArray(65536)
                    while (!stop) {
                        val n = input.read(buf)
                        if (n < 0) break
                        decoder.input.write(buf,0,n)
                    }
                }
            } else hardware { iio ->
                var filter: Decimator? = null
                var samples = 0L
                var start = 0L
                var firstBlock = 0L
                var nextUpdate = 0L
                status = "等待 IQ 数据"
                iio.stream(freq, manual, decodeRate = sampleRate) { data, rate ->
                    if (filter == null) {
                        filter = Decimator(rate, sampleRate)
                        start = elapsedRealtime()
                        firstBlock = data.size / 4L * sampleRate / rate
                    }
                    val iq = filter!!.convert(data)
                    decoder.input.write(iq)
                    samples += iq.size / 4
                    val now = elapsedRealtime()
                    if (now >= nextUpdate) {
                        nextUpdate = now + 250
                        val speed = (samples-firstBlock).coerceAtLeast(0) / (now-start).coerceAtLeast(1)
                        status = "接收中 · $frequency MHz · ±${sampleRate/2500} kHz"
                        val hint = if (now-start > 2500 && speed < sampleRate * 0.00093)
                            "\n吞吐不足，可能漏报，请调低带宽" else ""
                        metrics = "目标 ${sampleRate/1000} kS/s · 实测 $speed kS/s$hint"
                    }
                    !stop
                }
            }
        }
        status = "回放完成 · $count 条报文"
    }
    var limits by mutableStateOf<LongRange?>(null)
    var band by mutableStateOf(quickBands.first())
        private set
    var sensitivity by mutableIntStateOf(18)
    var newOnly by mutableStateOf(true)
    var spectrum by mutableStateOf(emptyList<Float>())
    var heldSpectrum by mutableStateOf(emptyList<Float>())
    var peaks by mutableStateOf(emptyList<Peak>())
    var latest by mutableStateOf<Peak?>(null)
    var progress by mutableFloatStateOf(0f)
    var stepHz by mutableLongStateOf(0)
    var sweepTime by mutableStateOf("")

    fun chooseBand(value: Band) {
        band = value
        peaks = emptyList()
        latest = null
        spectrum = emptyList()
        heldSpectrum = emptyList()
        progress = 0f
        stepHz = 0L
        sweepTime = ""
        if (!busy && owner == 4) status = ""
    }

    fun checkRange() = runTask {
        hardware { iio ->
            limits = iio.rxLimits()
            status = "已读取设备调谐范围"
        }
    }

    fun findFrequency() = runTask {
        hardware { iio ->
            val range = iio.rxLimits()
            limits = range
            val request = if (band.label == "全频") Band("全频",range.first,range.last) else band
            val plan = SweepPlan(request,range)
            if (request.label == "自定义") require(request == plan.band) { "自定义范围超出设备调谐范围" }
            chooseBand(plan.band)
            val total = plan.centers.size
            val single = total == 1
            val results = SweepResults(plan)
            val detector = Finder(plan.centers.first(),sensitivity,plan.rate,band.low..band.high)
            val bases = if (newOnly) Array(total) { Finder.baseline() } else null
            val start = elapsedRealtime()
            var lapStart = start
            var next = 0L
            var lap = 1
            var blocks = 0
            val warmup = if (newOnly) 800 else 0
            iio.sweep(plan) { data, step, center ->
                val index = step % total
                if (single && blocks == 0) detector.retune(center,bases?.get(0),warmup)
                val calibrating = newOnly && !single && lap == 1
                if (!single) detector.retune(center,bases?.get(index),if (calibrating) 14 else 0)
                // Skip the first two FFT frames after tuning.
                detector.feed(data, if (!single || blocks == 0) 2*2048*4 else 0)
                blocks++
                val now = elapsedRealtime()
                val end = !single && index == total-1
                if (!single || now >= next || stop) {
                    results.add(detector,now-start)
                }
                if (now >= next || stop || end) {
                    next = now+120
                    latest = results.latest
                    spectrum = results.current()
                    heldSpectrum = results.held()
                    peaks = results.peaks()
                    stepHz = center
                    progress = if (single) 0f else (index+1f)/total
                    val learning = calibrating || (single && !detector.ready)
                    status = when {
                        learning -> "正在记录背景，请先松开按键"
                        single -> "持续监听中 · 可以按键"
                        else -> "第 $lap 轮 · ${index+1} / $total"
                    }
                    val elapsed = now-lapStart
                    if (end) sweepTime = "上轮 %.1f 秒".format(elapsed/1000.0)
                    metrics = if (single) {
                        if (now-start > 2000 && blocks*32768L < (now-start)*2100)
                            "吞吐偏低，短按可能漏检" else "单窗口 · 持续采集"
                    } else {
                        val eta = if (index >= 3 && !end) " · 约剩 ${elapsed*(total-index-1)/(index+1)/1000+1} 秒" else ""
                        "调谐 %.3f MHz".format(center/1e6) + eta
                    }
                    if (single || end) results.resetTrace()
                }
                if (end) {
                    lapStart = now
                    lap++
                }
                !stop
            }
            metrics = if (single) "单窗口 · 已停止采集" else "本轮已扫 ${(progress*100).toInt()}% · $total 个窗口"
        }
    }

    override fun onCleared() { stop = true }
}
