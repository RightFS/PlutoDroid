package org.plutodroid

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
internal fun Fields(content:@Composable ColumnScope.()->Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom=28.dp),
        verticalArrangement=Arrangement.spacedBy(10.dp),content=content)
}

@Composable
internal fun Field(label:String,text:String,update:(String)->Unit) {
    OutlinedTextField(text,update,Modifier.fillMaxWidth(),label={Text(label)},singleLine=true)
}

@Composable
fun LinkScreen(r:Radio,usb:(()->Unit)->Unit) {
    var host by rememberSaveable { mutableStateOf(r.endpoint.substringBefore(':').ifEmpty{"192.168.2.1"}) }
    var port by rememberSaveable { mutableStateOf(r.endpoint.substringAfter(':',"30431")) }
    var target by rememberSaveable{mutableIntStateOf(0)}
    val valid=host.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9.-]{0,252}")) && port.toIntOrNull() in 1..65535
    fun use(target:String) {
        r.app.linkPrefs().edit().putString("endpoint",target).apply()
        r.endpoint=target
        r.status=""
        r.nodes=emptyList()
        r.limits=null
    }
    Fields {
        Text("当前连接方式 · "+r.endpoint.ifEmpty{"USB 自动识别"},style=MaterialTheme.typography.titleMedium)
        Text("所有工具共用此设置。仅在可信局域网使用明文 IIOD，设备需支持文本协议。")
        if(!r.busy) {
            Field("Pluto 地址或主机名",host){host=it.trim()}
            Field("TCP 端口",port){port=it.trim()}
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button({use("$host:$port");r.inspect()},enabled=valid){Text("使用网络并连接")}
                OutlinedButton({use("")}){Text("切回 USB")}
            }
            HorizontalDivider()
            Text("接收吞吐测试",style=MaterialTheme.typography.titleMedium)
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                for(n in listOf(0,4,8,12,16,20,24,28)) FilterChip(target==n,{target=n},
                    {Text(if(n==0)"设备当前速率" else "$n MS/s")})
            }
            if(target>0) Text("目标载荷 ${target*32} Mbps · 不含协议开销")
            Button({usb{r.test(if(target==0)null else target*1000000)}}){Text("测试当前链路 · 10 秒")}
            Text("保持原频点。指定速率时会临时调整接收参数，结束时尝试恢复。实测包含设备、传输和手机处理开销，不能保证无丢样。")
        }
    }
}

data class WatchConfig(val channels:List<Long>,val dwell:Int,val before:Int,val after:Int,val threshold:Int,val adaptive:Boolean,
    val margin:Int=10,val minWidth:Int=0,val maxWidth:Int=0,val mode:Int=0,val model:String="",
    val delay:Int=0,val duration:Int=0)
data class WatchReading(val level:Int,val hits:Int,val time:Long)

class ReceiverTools(private val r:Radio) {
    val readings=mutableStateMapOf<Long,WatchReading>()
    var satEntry by mutableStateOf<Entry?>(null)
    var chart by mutableStateOf<FloatArray?>(null)
    var span by mutableIntStateOf(0)
    var center by mutableLongStateOf(0)
    private val prefs=r.app.getSharedPreferences("monitor",0)
    var stations by mutableStateOf(prefs.getString("channels",null) ?: "315, 433.92, 434.04, 868, 915")
    var exclude by mutableStateOf(prefs.getString("exclude",null).orEmpty())
    val events=mutableStateListOf<String>()

    fun monitor(cfg:WatchConfig)=r.runTask {
        prefs.edit().putString("channels",stations).putString("exclude",exclude).apply()
        r.archive.prepare()
        for(second in cfg.delay downTo 1) {
            r.status="等待启动 · $second 秒"
            repeat(10) {
                if(r.stop) return@runTask
                Thread.sleep(100)
            }
        }
        r.hardware { iio -> runWatch(cfg,iio,r.archive){r.stop} }
        if(!r.stop) r.status="定时监听已完成"
    }

    fun runWatch(cfg:WatchConfig,iio:Iio,archive:Archive,stop:()->Boolean) {
        readings.clear()
        events.clear()
        val deadline=if(cfg.duration==0) Long.MAX_VALUE else android.os.SystemClock.elapsedRealtime()+cfg.duration*1000L
        val detectors=cfg.channels.map{Burst(cfg.margin.toDouble())}
        val history=ArrayDeque<ByteArray>()
        var writer:WatchClip?=null
        var hold=false
        var blocks=0
        var remaining=0
        var captured=0
        fun finish() {
            val w=writer ?: return
            writer=null
            val result=w.finish()
            events.add(0,"%tT  ".format(w.timestamp)+dialText(w.setup.hz)+" MHz · "+result)
            if(events.size>100) events.removeAt(100)
        }
        val range=iio.rxLimits()
        require(cfg.channels.all{it in range}){"存在超出设备范围的频点"}
        try {
            iio.monitor(cfg.channels,{hold}) { data,rate,index,actual ->
                val k=index%cfg.channels.size
                val hz=cfg.channels[k]
                val detector=detectors[k]
                val burst=detector.detect(data)
                val hit=cfg.mode==4 || (detector.level>=cfg.threshold && (!cfg.adaptive || burst) &&
                    (cfg.maxWidth==0 || occupiedWidth(data,rate) in cfg.minWidth..cfg.maxWidth))
                val length=data.size/4
                val previous=readings[hz]?.hits ?: 0
                val trigger=hit && writer==null
                readings[hz]=WatchReading(detector.level,previous+if(trigger)1 else 0,System.currentTimeMillis())
                if(trigger) {
                    val setup=Setup(actual,500000,null,null,"多频触发",r.rf.rx?.mode,r.rf.rx?.gain)
                    writer=WatchClip(r,archive,setup,rate,cfg)
                    for(b in history) writer!!.offer(b)
                    history.clear()
                    captured=0
                }
                val w=writer
                if(w!=null) {
                    if(hit) remaining=rate/1000*cfg.after
                    else remaining-=length
                    w.offer(data)
                    captured+=length
                    hold=remaining>0 && captured<rate*w.seconds
                    if(!hold) finish()
                } else {
                    history.addLast(data)
                    while(history.size>0 && (history.size-1)*length>=rate/1000*cfg.before) history.removeFirst()
                    hold=(++blocks)*length<rate/1000*cfg.dwell
                }
                r.status=(if(writer!=null)"触发录制" else "轮询")+" · ${dialText(actual)} MHz"
                r.metrics="${detector.level} dBFS · 累计触发 ${readings.values.sumOf{it.hits}} 次"
                if(!hold) { blocks=0; history.clear() }
                !stop() && android.os.SystemClock.elapsedRealtime()<deadline
            }
        } finally { finish() }
    }
}

@Composable
fun MonitorScreen(r:Radio,usb:(()->Unit)->Unit) {
    val tools=r.extras
    var dwell by rememberSaveable{mutableStateOf("500")}
    var before by rememberSaveable{mutableStateOf("150")}
    var after by rememberSaveable{mutableStateOf("500")}
    var threshold by rememberSaveable{mutableFloatStateOf(-35f)}
    var adaptive by rememberSaveable{mutableStateOf(true)}
    var advanced by rememberSaveable{mutableStateOf(false)}
    var margin by rememberSaveable{mutableFloatStateOf(10f)}
    var mode by rememberSaveable{mutableIntStateOf(0)}
    var model by rememberSaveable{mutableStateOf("")}
    var minWidth by rememberSaveable{mutableStateOf("0")}
    var maxWidth by rememberSaveable{mutableStateOf("0")}
    var delay by rememberSaveable{mutableStateOf("0")}
    var duration by rememberSaveable{mutableStateOf("0")}
    fun parse(s:String)=s.trim().split(Regex("[,，\\s]+")).filter{it.isNotEmpty()}.map(::dialHz).distinct()
    val channels=runCatching{parse(tools.stations)-parse(tools.exclude).toSet()}.getOrNull()
    val valid=(mode!=2 || model.isNotBlank()) && delay.toIntOrNull() in 0..86400 && duration.toIntOrNull() in 0..86400 &&
        minWidth.toIntOrNull() in 0..500 && maxWidth.toIntOrNull() in (minWidth.toIntOrNull() ?: 0)..500 &&
        channels!=null && channels.size in 1..64 && channels.all{it in 1..6000000000L} &&
        dwell.toIntOrNull() in 50..10000 && before.toIntOrNull() in 0..2000 && after.toIntOrNull() in 50..5000
    Fields {
        if(!r.busy) {
            Field("频点 MHz · 逗号分隔",tools.stations){tools.stations=it}
            Field("每站停留 50–10000 ms",dwell){dwell=it}
            Field("预录 0–2000 ms",before){before=it}
            Field("信号结束后保留 50–5000 ms",after){after=it}
            Text("触发门限 ${threshold.toInt()} dBFS")
            Slider(threshold,{threshold=it},valueRange=-80f..0f)
            FilterChip(adaptive,{adaptive=!adaptive},{Text("同时要求超过本频点噪底 ${margin.toInt()} dB")})
            TextButton({advanced=!advanced}){Text(if(advanced)"收起高级触发" else "高级触发 · "+watchModes[mode])}
            if(advanced) {
                Field("排除频点 MHz · 逗号分隔",tools.exclude){tools.exclude=it}
                if(adaptive) Slider(margin,{margin=it},valueRange=3f..40f)
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                    watchModes.forEachIndexed { i,label -> FilterChip(mode==i,{mode=i},{Text(label)}) }
                }
                if(mode==2) Field("rtl_433 型号 · 精确匹配 model",model){model=it}
                if(mode in 1..3) Text("每次触发后最多采集 2 秒再尝试解码。解码期间暂停轮询。未识别也可能是弱信号。")
                if(mode==4) Text("忽略门限和带宽，立即开始分段录制，每站约 10 秒。")
                Field("最小频宽 kHz",minWidth){minWidth=it}
                Field("最大频宽 kHz · 两项填 0 关闭",maxWidth){maxWidth=it}
                Text("按 512 点频谱最高点下方 12 dB 内的跨度筛选，多个载波会影响结果。")
                Field("延迟启动秒数 · 0 立即",delay){delay=it}
                Field("运行秒数 · 0 手动停止",duration){duration=it}
            }
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                Button({
                    if(r.archive.location==null) r.openArchive(10)
                    else {
                        val cfg=WatchConfig(channels!!,dwell.toInt(),before.toInt(),after.toInt(),threshold.toInt(),adaptive,
                            margin.toInt(),minWidth.toInt(),maxWidth.toInt(),mode,model.trim(),delay.toInt(),duration.toInt())
                        usb{tools.monitor(cfg)}
                    }
                },enabled=valid){Text(if(r.archive.location==null)"设置档案" else "开始监听")}
                OutlinedButton({r.openArchive(10)}){Text("查看 IQ")}
            }
            if(!valid) Text("请输入 1–64 个有效频点和范围内的时长。")
            Text("前台轮询，非同时接收。预录限本次驻留，时长按采样块取整。存满即停。")
        }
        if(tools.events.isNotEmpty()) {
            Text("最近活动",style=MaterialTheme.typography.titleMedium)
            for(event in tools.events.take(5)) Text(event,style=MaterialTheme.typography.bodySmall)
        }
        for((hz,value) in tools.readings.toSortedMap()) {
            Text("${dialText(hz)} MHz   ${value.level} dBFS   × ${value.hits}   %tT".format(value.time))
            LinearProgressIndicator(progress={((value.level+80)/80f).coerceIn(0f,1f)},modifier=Modifier.fillMaxWidth())
        }
    }
}

private val watchModes=listOf("仅 IQ","IQ 并解码","指定型号","仅未识别","连续定时")

private fun occupiedWidth(data:ByteArray,rate:Int):Int {
    val spectrum=Spectrum(data.size/4)
    fun sample(j:Int)=((data[j].toInt() and 255) or (data[j+1].toInt() shl 8)) shl 20 shr 20
    for(j in data.indices step 4) spectrum.accept(j/4,sample(j),sample(j+2))
    val limit=spectrum.peaks.max()-12f
    val span=spectrum.peaks.indexOfLast{it>=limit}-spectrum.peaks.indexOfFirst{it>=limit}+1
    return (span*rate.toLong()/spectrum.bins/1000).toInt()
}

// Decode-gated clips are bounded in RAM until the decision to keep them.
// Other modes stream directly to the existing shared archive writer.
internal class WatchClip(private val r:Radio,private val archive:Archive,val setup:Setup,
                         private val rate:Int,private val cfg:WatchConfig) {
    val timestamp=System.currentTimeMillis()
    private val writer=if(cfg.mode in 1..3) null else RawWriter(archive,setup,rate,false)
    val seconds=if(writer==null) 2 else 10
    private val pending=ArrayList<ByteArray>()
    private var lastSample=timestamp
    fun offer(data:ByteArray) {
        lastSample=System.currentTimeMillis()
        if(writer==null) pending.add(data)
        else check(writer.offer(data,r.rf.rx)){writer.failure}
    }
    fun finish():String {
        if(writer!=null) {
            writer.close()
            check(writer.failure.isEmpty()){writer.failure}
            return "已录制"
        }
        val frames=mutableListOf<String>()
        val filter=Decimator(rate,500000)
        Decoder(r.app,"cs16",setup.hz,null,500000){if(frames.size<500)frames.add(it)}.use { d ->
            for(b in pending) d.input.write(filter.convert(b))
        }
        val models=frames.map{org.json.JSONObject(it).optString("model")}
        if(cfg.mode==2 && models.none{it.equals(cfg.model,true)}) return "型号不匹配"
        if(cfg.mode==3 && frames.isNotEmpty()) return "已识别，跳过"
        val bytes=pending.sumOf{it.size.toLong()/4*3}
        require(bytes<=archive.quota-archive.used() && archive.usableSpace>bytes+128000000L){"存储配额或空间不足"}
        val start=lastSample-pending.sumOf{it.size.toLong()/4}*1000/rate
        val id=archive.add(start,setup,rate,null)
        var saved=0L
        try {
            archive.output(id).use { out ->
                for(b in pending) {
                    val packed=Iq12.pack(b)
                    out.write(packed)
                    saved+=packed.size
                }
            }
        } finally { archive.finish(id,saved) }
        for(line in frames) {
            val relative=org.json.JSONObject(line).optString("time").removePrefix("@").removeSuffix("s").toDoubleOrNull() ?: 0.0
            archive.add(start+(relative*1000).toLong(),setup,rate,line,id)
        }
        return "IQ #$id · "+(models.firstOrNull() ?: "未识别")
    }
}
