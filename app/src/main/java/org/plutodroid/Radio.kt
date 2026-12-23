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
    val rf=RfState(app)
    var protocol by mutableStateOf("")
    @Volatile var stop = false
    @Volatile private var disposed=false

    var endpoint by mutableStateOf(app.endpoint())
    val extras=ReceiverTools(this)
    val television=Television(this)
    internal fun runTask(action: () -> Unit) {
        if (busy) return
        rf.begin()
        owner = page
        metrics = ""
        source = ""
        busy = true
        stop = false
        status = "正在连接…"
        thread {
            try {
                action()
                if (stop) status = if(owner==7 && rawFailure.isNotEmpty()) rawFailure else "已停止"
            } catch (e: Exception) {
                status = "操作失败 · " + (e.message ?: e.javaClass.simpleName)
                Log.e("PlutoDroid", status, e)
            } finally {
                rf.transmitting=false
                busy = false
                if(disposed) archive.close()
            }
        }
    }
    internal fun hardware(action: (Iio) -> Unit) {
        app.connect().use { bus ->
            val iio = Iio(bus,rf,rfTool(owner))
            nodes = iio.nodes
            details = buildMap {
                putAll(iio.info)
                if(bus is DirectUsb) app.pluto()?.let { dev ->
                    put("USB VID:PID", "%04x:%04x".format(dev.vendorId,dev.productId))
                    for (n in 0 until dev.interfaceCount) {
                        val iface = dev.getInterface(n)
                        put("USB ${iface.id}", "${iface.name.orEmpty()} · ${iface.endpointCount} endpoints")
                    }
                }
                for (node in nodes) if (node.formats.isNotEmpty())
                    put(node.name + " · scan", node.formats.toString())
            }
            source = when(bus) { is DirectUsb -> "USB 直连"; is NetworkIio -> "IIOD · $endpoint"; else -> "Mac 调试桥" }
            action(iio)
        }
    }
    fun refreshRf()=runTask {
        hardware { it.readRf() }
        status="已读取射频参数"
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
    fun test(requested:Int?=null) = runTask {
        metrics = ""
        hardware { iio ->
            val phy = nodes.first { it.name == "ad9361-phy" }
            val lo = iio.read(phy, "OUTPUT altvoltage0 frequency")
            status = "IIO 正常 · RX $lo Hz"
            var bytes = 0L
            var zero = 0L
            var clipped = 0L
            var start = 0L
            var configured = 0
            var nextUpdate=0L
            val measure:(ByteArray,Int)->Boolean={ data, rate ->
                if(start==0L) start=elapsedRealtime()
                configured = rate
                for (p in data.indices step 2) {
                    val v = (data[p].toInt() and 255) or (data[p+1].toInt() shl 8)
                    if (v == 0) zero++
                    if ((v and 4095) in 2047..2048) clipped++
                }
                bytes += data.size
                val ms = (elapsedRealtime() - start).coerceAtLeast(1)
                if(ms>=nextUpdate || ms>=10000) {
                    nextUpdate=ms+250
                    metrics = "%.1f / 10 s · %.2f MB/s · %.1f Mbps\n配置 %.3f MS/s   ·   实测 %.3f MS/s\n零值 %.2f%%   ·   削顶 %.2f%%".format(
                        ms/1e3,bytes/ms/1e3,bytes*8.0/ms/1e3,rate/1e6,bytes/ms/4e3,200.0*zero/bytes,200.0*clipped/bytes)
                }
                !stop && ms < 10000
            }
            if(requested==null) iio.stream(null,block=measure)
            else iio.raw(lo.toLong(),requested){data,rate,_->measure(data,rate)}
            status = if (zero == bytes/2) "警告 · 样本全零" else if (bytes/4 < configured*9L) "采集完成 · 吞吐低于配置速率" else "采集完成 · ${bytes/4} 个 IQ 样本"
        }
    }
    val archive=Archive(app)
    var recording by mutableStateOf(archive.mode)
    var storageWarning by mutableStateOf("")
    private fun showFrame(line:String):Event {
        val event=Event(count+1,line)
        events=listOf(event)+events.take(4999)
        count++
        return event
    }
    fun replay(entry:Entry) {
        if(busy) return
        page=1
        runTask {
            events=emptyList()
            count=0
            storageWarning=""
            val s=entry.setup
            source="历史 IQ #${entry.clip} · ${dialText(s.hz)} MHz"
            status="重新解码中"
            val filter=Decimator(entry.input,s.rate)
            Decoder(app,"cs16",s.hz,s.protocol,s.rate) { line ->
                runCatching { showFrame(line) }.onFailure { Log.e("PlutoDroid","JSON",it) }
            }.use { decoder ->
                archive.read(entry.clip) {
                    decoder.input.write(filter.convert(it))
                    !stop
                }
            }
            status="回放完成 · $count 条报文 · 未重复入库"
        }
    }
    fun decode(uri: Uri? = null, format: String = "cs16") = runTask {
        val freq = frequency.toBigDecimal().movePointRight(6).longValueExact()
        require(freq in 1..6000000000L) { "频率超出范围" }
        val proto = protocol.takeIf { it.isNotBlank() }?.toInt()
        require(proto == null || proto > 0) { "协议编号应为正整数" }
        events = emptyList()
        count = 0
        metrics = ""
        val sampleRate = if (uri == null) liveRate else 250000
        storageWarning=""
        archive.prepare()
        val mode=archive.mode
        recording=mode
        val setup=Setup(freq,sampleRate,null,proto,
            if(uri==null) mode.title else "导入 $format")
        val capture=java.util.concurrent.atomic.AtomicReference<Capture>()
        try {
            Decoder(app, format, freq, proto, sampleRate) { line ->
                try {
                    val event=showFrame(line)
                    val seconds=event.json.optString("time").removePrefix("@").removeSuffix("s").toDoubleOrNull()
                    if(uri!=null) archive.add(System.currentTimeMillis(),setup,sampleRate,line)
                    else checkNotNull(capture.get()).decoded(line,seconds)
                } catch(e:Exception) {
                    storageWarning="报文保存失败 · ${e.message}"
                    Log.e("PlutoDroid","archive",e)
                }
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
                    iio.stream(freq, decodeRate = sampleRate) { data, rate ->
                        if (filter == null) {
                            capture.set(Capture(archive,setup,rate,mode) { storageWarning=it })
                            filter = Decimator(rate, sampleRate)
                            start = elapsedRealtime()
                            firstBlock = data.size / 4L * sampleRate / rate
                        }
                        capture.get().push(data,rf.rx)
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
        } finally { capture.get()?.close() }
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

    var txEntry by mutableStateOf<Entry?>(null)
    var offlineResult by mutableStateOf("")
    fun openPacket(entry:Entry?=null) {
        if(busy) return
        txEntry=entry
        offlineResult=""
        status=""
        metrics=""
        page=8
    }
    fun previewPacket(plan:Transmission)=runTask {
        status="本机试解码 · 不发射"
        offlineResult=""
        var frames=0
        val result=StringBuilder()
        val rate=minOf(plan.rate,2000000)
        val output=if(plan.rate%rate==0)rate else 500000
        val filter=if(output!=plan.rate) Decimator(plan.rate,output) else null
        Decoder(app,"cs16",plan.hz,null,output) { line ->
            if(frames++<4) result.appendLine(line)
        }.use { decoder ->
            plan.withInput(archive) { input ->
                while(!stop) {
                    val block=input.next() ?: break
                    if(filter==null) decoder.input.write(block)
                    else {
                        // Decimator consumes right-aligned signed 12-bit components.
                        for(i in block.indices step 2) {
                            val v=((block[i].toInt() and 255) or (block[i+1].toInt() shl 8)) shr 4
                            block[i]=v.toByte()
                            block[i+1]=(v shr 8).toByte()
                        }
                        decoder.input.write(filter.convert(block))
                    }
                }
            }
            decoder.input.write(ByteArray(output/5))
        }
        status="本机试解码 · $frames 条报文 · 未发射"
        offlineResult=if(frames==0) "默认协议集未识别该波形。请检查编码、前导、时序和校验位。" else result.toString()
    }
    fun sendOnce(plan:Transmission) {
        if(page!=8 || busy) return
        runTask {
            require(packetChannel(plan.hz))
            offlineResult=""
            val limit=elapsedRealtime()+15000L
            fun active()=!stop && !disposed && page==8 && elapsedRealtime()<limit
            plan.withInput(archive) { input ->
                if(!active()) return@withInput
                hardware { iio ->
                    val phy=iio.nodes.first { it.name=="ad9361-phy" }
                    val dac=iio.nodes.first { it.name=="cf-ad9361-dds-core-lpc" }
                    val limits=frequencyLimits(iio.attr(phy,"OUTPUT altvoltage1 frequency_available"))
                    require(plan.hz in limits) { "设备不支持此发射频率" }
                    status="准备单次发送 · ${dialText(plan.hz)} MHz"
                    iio.readRf()
                    iio.sendPacket(phy,dac,plan.hz,plan.rate,plan.gain,::active,{
                        rf.current=RfTool.DATA
                        rf.transmitting=true
                        rf.tx=plan.gain
                        status="发送中 · ${dialText(plan.hz)} MHz · ${plan.gain} dB"
                    },input)
                    if(!stop) {
                        check(active() && input.delivered==plan.count) { "发送超时或未完成" }
                        status="已提交 ${plan.count} 对 IQ · 发射参数已恢复"
                    }
                }
            }
        }
    }

    var labReference by mutableStateOf<LabSnapshot?>(null)
    var labOrigin=0
    var labEntry by mutableStateOf<Entry?>(null)
    fun openLab(entry:Entry) {
        if(archiveOrigin!=9) labOrigin=6
        labEntry=entry
        page=9
    }

    var archiveOrigin=1
    fun openArchive(from:Int) {
        if(from==9) labOrigin=0
        archiveOrigin=from
        page=6
    }
    var rawOrigin=0
    var rawFrequency by mutableStateOf("433.92")
    var rawRate by mutableIntStateOf(500000)
    var rawRolling by mutableStateOf(false)
    @Volatile var rawFailure=""
    fun startRaw() {
        if(busy) return
        val hz=runCatching { dialHz(rawFrequency) }.getOrNull()
        if(hz==null || hz<=0 || hz>6000000000L) {
            owner=7
            status="请输入有效的中心频率"
            metrics=""
            return
        }
        val rate=rawRate
        val rolling=rawRolling
        val service=android.content.Intent(app,RawService::class.java)
        rawFailure=""
        RawService.active=this
        try {
            app.startForegroundService(service)
        } catch(e:Exception) {
            RawService.active=null
            owner=7
            metrics=""
            status="无法启动录制 · ${e.message}"
            return
        }
        runTask {
            try {
                archive.prepare()
                val session=java.text.SimpleDateFormat("MMdd-HHmmss",java.util.Locale.US).format(java.util.Date())
                hardware { iio ->
                    val range=iio.rxLimits()
                    limits=range
                    require(hz in range) { "该板可调范围 ${dialText(range.first)}–${dialText(range.last)} MHz" }
                    var recorder:RawWriter?=null
                    var samples=0L
                    var start=0L
                    var next=0L
                    var slow=false
                    try {
                        iio.raw(hz,rate) { data,input,actual ->
                            if(stop) return@raw false
                            if(recorder==null) {
                                val setup=Setup(actual,minOf(rate,2000000),null,null,"RAW $session")
                                recorder=RawWriter(archive,setup,input,rolling)
                                start=elapsedRealtime()
                                source+=" · RAW $session"
                            }
                            if(!recorder!!.offer(data,rf.rx)) return@raw false
                            samples+=data.size/4
                            val now=elapsedRealtime()
                            if(now>=next) {
                                next=now+300
                                val elapsed=now-start
                                val speed=(samples-data.size/4)*1000.0/maxOf(1L,elapsed)
                                if(elapsed>2000 && speed<input*.95) slow=true
                                status="RAW 录制中 · ${dialText(actual)} MHz"
                                metrics="%.1f 秒 · 已写 %.2f MB · %d kS/s".format(elapsed/1000.0,recorder!!.samples*3e-6,input/1000)+
                                    if(elapsed>2000 && speed<input*.95) "\n吞吐偏低，可能丢样，建议降低采样率" else ""
                            }
                            !stop
                        }
                    } finally { recorder?.close() }
                    val failure=recorder?.failure.orEmpty()
                    samples=recorder?.samples ?: 0L
                    if(failure.isNotEmpty()) status=failure.replace("已暂停","录制停止")
                    metrics="本次共写入 %.2f MB · ${samples} 对 IQ".format(samples*3e-6)+
                        if(slow) "\n录制期间吞吐偏低，可能丢样" else ""
                }
            } finally {
                RawService.active=null
                app.stopService(service)
            }
        }
    }

    val tuner = Tuner(app)
    fun scanFm() = runTask {
        tuner.disarm()
        tuner.candidates=emptyList()
        hardware { iio ->
            val range=iio.rxLimits()
            val channels=(875..1080).map { it*100000L }.filter { it in range }
            require(channels.isNotEmpty()) { "该板无法直收 FM 广播段" }
            val results=mutableListOf<Pair<Long,Float>>()
            iio.scanFm(channels) { data,rate,index ->
                val iq=if(rate==500000) data else Decimator(rate,500000).convert(data,true)
                val score=Modem.score(iq)
                if (score>0) {
                    results.add(channels[index] to score)
                    val chosen=mutableListOf<Long>()
                    for((f,_) in results.sortedByDescending { it.second })
                        if(chosen.none { kotlin.math.abs(it-f)<200000 }) chosen.add(f)
                    tuner.candidates=chosen
                }
                status="FM 搜台 · ${dialText(channels[index])} MHz · ${index+1}/${channels.size}"
                !stop
            }
            status="搜台结束 · ${tuner.candidates.size} 个候选频点"
        }
    }
    fun listen() = runTask {
        hardware { iio ->
            tuner.run(iio,{stop}) { status=it }
        }
    }
    override fun onCleared() {
        disposed=true
        tuner.disarm()
        stop=true
        if(!busy) archive.close()
    }
}
