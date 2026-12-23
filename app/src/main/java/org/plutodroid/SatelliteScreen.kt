package org.plutodroid

import android.net.Uri
import android.os.SystemClock.elapsedRealtime
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import kotlin.math.*

private fun Radio.satellite(hz:Long,rate:Int,entry:Entry?,config:DvbConfig,uri:Uri?)=runTask {
    extras.chart=null
    var next=0L
    var samples=0L
    var demod:DvbStream?=null
    var startMs=0L
    val output=uri?.let{checkNotNull(app.contentResolver.openOutputStream(it)).buffered(65536)}
    output.use {
        fun consume(data:ByteArray,input:Int,actual:Long):Boolean {
            if(stop) return false
            if(output!=null && demod==null) {
                demod=DvbStream(app.applicationInfo.nativeLibraryDir+"/libleandvb.so",config,input,output)
            }
            val now=elapsedRealtime()
            if(startMs==0L) startMs=now
            samples+=data.size/4
            if(now>=next) {
                next=now+250
                val n=minOf(4096,data.size/4)
                val lab=Lab(n,input)
                lab.feed(data.copyOf(n*4))
                val spec=lab.finish().spectrum.peaks
                extras.span=input
                extras.center=actual
                extras.chart=spec
                val peak=spec.max()
                val floor=spec.sorted()[spec.size/2]
                status=if(output==null)"中频频谱" else "解调中 · ${demod?.packets} 个 TS 包"
                metrics="%.1f dBFS · 峰值比中位数高 %.1f dB\n%.2f MS/s · 已处理 %.2f 秒".format(peak,peak-floor,input/1e6,samples.toDouble()/input)
            }
            if(entry==null && now-startMs>1500 && samples*1000.0/(now-startMs)<input*0.95 &&
                !metrics.contains("可能丢样")) metrics+="\n实际吞吐偏低，可能丢样"
            demod?.feed(data)
            return !stop
        }
        try {
            if(entry==null) hardware { iio ->
                require(hz in iio.rxLimits()){"中频不在设备范围内"}
                iio.raw(hz,rate,::consume)
            } else {
                source="IQ #${entry.clip} · 离线"
                archive.read(entry.clip){consume(it,entry.input,entry.setup.hz)}
            }
        } finally {
            demod?.let { d ->
                d.close()
                metrics=if(d.packets>0) "已输出 ${d.packets} 个 TS 包 · ${d.packets*188} 字节" else "未获得 TS 包，检查符号率、频偏、反相和信号质量"
            }
        }
    }
    status="处理完成"
}

@Composable
fun SatelliteScreen(r:Radio,usb:(()->Unit)->Unit) {
    val t=r.extras
    var lat by rememberSaveable{mutableStateOf("")}
    var lon by rememberSaveable{mutableStateOf("")}
    var orbit by rememberSaveable{mutableStateOf("")}
    var rf by rememberSaveable{mutableStateOf("11500")}
    var lo by rememberSaveable{mutableStateOf("9750")}
    var rate by rememberSaveable{mutableIntStateOf(4000000)}
    var symbol by rememberSaveable{mutableStateOf("1000")}
    var s2 by rememberSaveable{mutableStateOf(false)}
    var invert by rememberSaveable{mutableStateOf(false)}
    var fec by rememberSaveable{mutableStateOf("1/2")}
    val entry=t.satEntry
    val hz=entry?.setup?.hz ?: runCatching {
        val x=dialHz(rf)
        val y=dialHz(lo)
        require(x>0 && y>=0)
        abs(x-y)
    }.getOrDefault(0L)
    val input=entry?.input ?: rate
    val cfg=DvbConfig(runCatching{symbol.toBigDecimal().movePointRight(3).intValueExact()}.getOrDefault(0),s2,fec,invert)
    val save=rememberLauncherForActivityResult(CreateDocument("video/mp2t")){uri ->
        if(uri!=null) {
            if(entry==null) usb{r.satellite(hz,rate,null,cfg,uri)}
            else r.satellite(hz,rate,entry,cfg,uri)
        }
    }
    Fields {
        t.chart?.let { spec ->
            Text("中频 ${dialText(t.center)} MHz · 跨度 ${dialText(t.span.toLong())} MHz")
            Canvas(Modifier.fillMaxWidth().height(136.dp).background(Color(0xff0a1627))) {
                for(j in spec.indices) {
                    val x=j*size.width/spec.size
                    drawLine(Color(0xff51e4c1),Offset(x,size.height),Offset(x,(-spec[j]/100f).coerceIn(0f,1f)*size.height),size.width/spec.size)
                }
            }
        }
        if(!r.busy) {
            Text("接收源",style=MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                FilterChip(entry==null,{t.satEntry=null},{Text("实时中频")})
                FilterChip(entry!=null,{r.openArchive(12)},{Text(entry?.let{"IQ #${it.clip} · 更换"} ?: "选择档案")})
            }
            if(entry==null) {
                Field("下行频率 MHz",rf){rf=it}
                Field("本振 MHz · 直接输入中频填 0",lo){lo=it}
                Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    for(n in listOf(1,2,4,8,12,16,20,24,28)) FilterChip(rate==n*1000000,{rate=n*1000000},{Text("$n MS/s")})
                }
                Button({usb{r.satellite(hz,rate,null,cfg,null)}},enabled=hz>0){Text("实时频谱 · ${dialText(hz)} MHz")}
                Text("仅接收已转换的中频，Pluto 不提供 LNB 供电。高采样率可能丢样。")
            } else Text("${dialText(hz)} MHz · $input S/s")
            Text("数字电视 · MPEG-TS",style=MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                FilterChip(!s2,{s2=false},{Text("DVB-S")})
                FilterChip(s2,{s2=true},{Text("DVB-S2")})
                FilterChip(invert,{invert=!invert},{Text("频谱反相")})
            }
            if(!s2) Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                for(v in listOf("1/2","2/3","3/4","5/6","7/8")) FilterChip(v==fec,{fec=v},{Text(v)})
            }
            Field("符号率 kSym/s · 10–${input/2000}",symbol){symbol=it}
            Button({save.launch("Pluto_${hz}.ts")},enabled=hz>0 && cfg.symbol in 10000..input/2){Text("解调并保存 TS")}
            Text("适用于窄带公开信号。DVB-S2 为实验性硬判决纠错。未锁定时输出为空，使用外部播放器打开 TS。")
            HorizontalDivider()
            Text("地球同步卫星寻星 · 真北为 0°",style=MaterialTheme.typography.titleMedium)
            Field("站点纬度 ° · 南负",lat){lat=it}
            Field("站点经度 ° · 西负",lon){lon=it}
            Field("卫星经度 ° · 西负",orbit){orbit=it}
            val angles=runCatching{pointing(lat.toDouble(),lon.toDouble(),orbit.toDouble())}.getOrNull()
            if(angles!=null) Text("方位 %.2f° · 仰角 %.2f°".format(angles.first,angles.second)+if(angles.second<=0)" · 地平线以下" else "")
            else Text("请输入有效经纬度。角度按球形地球估算。")
        }
    }
}
