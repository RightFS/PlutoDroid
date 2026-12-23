package org.plutodroid

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.util.VLCVideoLayout

@Composable
private fun TvPlayer(r:Radio,session:VideoSession) {
    val context=LocalContext.current
    val view=remember{VLCVideoLayout(context)}
    var state by remember{mutableStateOf("等待节目流")}
    AndroidView(factory={view},modifier=Modifier.fillMaxWidth().aspectRatio(16f/9).background(Color.Black))
    Text(state,style=MaterialTheme.typography.bodySmall)
    DisposableEffect(session) {
        val vlc=LibVLC(context.applicationContext,arrayListOf("--no-video-title-show","--no-spu"))
        val player=MediaPlayer(vlc)
        view.keepScreenOn=true
        player.attachViews(view,null,false,false)
        player.setEventListener { event ->
            if(r.television.session===session) when(event.type) {
                MediaPlayer.Event.Playing -> state="正在播放 · SID ${session.station.program.id}"
                MediaPlayer.Event.EncounteredError -> {
                    state="播放失败"
                    r.metrics="无法播放，请检查传输质量和音视频编码"
                    r.stop=true
                }
                MediaPlayer.Event.EndReached -> session.ended=true
            }
        }
        try {
            val media=Media(vlc,session.read.fileDescriptor)
            media.setHWDecoderEnabled(true,false)
            media.addOption(":demux=ts")
            media.addOption(":program=${session.station.program.id}")
            media.addOption(":file-caching=900")
            player.media=media
            media.release()
            player.play()
        } catch(e:Exception) {
            r.metrics="播放器启动失败 · ${e.message}"
            r.stop=true
        }
        onDispose {
            view.keepScreenOn=false
            if(r.television.session===session) r.stop=true
            player.setEventListener(null)
            player.detachViews()
            kotlin.concurrent.thread {
                player.stop()
                player.release()
                vlc.release()
            }
        }
    }
}

@Composable
fun TvScreen(r:Radio,usb:(()->Unit)->Unit) {
    val tv=r.television
    var area by rememberSaveable{mutableStateOf("深港")}
    var custom by rememberSaveable{mutableStateOf("474")}
    var manual by rememberSaveable{mutableStateOf(false)}
    var pn by rememberSaveable{mutableIntStateOf(420)}
    var profile by rememberSaveable{mutableStateOf("22")}
    var results by rememberSaveable{mutableStateOf(false)}
    var clear by remember{mutableStateOf(false)}
    val open=rememberLauncherForActivityResult(OpenDocument()){uri->if(uri!=null)tv.inspectFile(uri)}
    val session=tv.session
    if(session!=null) {
        key(session){TvPlayer(r,session)}
        return
    }
    val channels=tvRegions[area]?.map{it*1000000L} ?: runCatching {
        custom.trim().split(Regex("[,，\\s]+")).map(::dialHz).distinct()
    }.getOrDefault(emptyList())
    if(clear) AlertDialog(onDismissRequest={clear=false},title={Text("清空已存电视节目？")},
        confirmButton={TextButton({tv.save(emptyList());clear=false}){Text("清空")}},
        dismissButton={TextButton({clear=false}){Text("取消")}})
    Fields {
        if(tv.scanning) LinearProgressIndicator(progress={tv.progress},modifier=Modifier.fillMaxWidth())
        if(!r.busy) {
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                for(region in tvRegions.keys+"自定") FilterChip(area==region,{area=region},{Text(region)})
            }
            if(area=="自定") {
                Field("中心频率 MHz · 多个用逗号分隔",custom){custom=it}
                FilterChip(manual,{manual=!manual},{Text(if(manual)"指定传输参数" else "自动识别 PN 与调制")})
                if(manual) {
                    Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                        for(n in listOf(420,595,945)) FilterChip(pn==n,{pn=n},{Text("PN$n")})
                    }
                    Field("系统信息序号 3–24",profile){profile=it}
                }
            } else {
                Text(if(area=="UHF")"474–698 MHz · 间隔 8 MHz"
                    else channels.joinToString("  "){dialText(it)}+" MHz",style=MaterialTheme.typography.bodyMedium)
            }
            val forced=area=="自定" && manual
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                Button({
                    val mode=if(forced)DtmbMode(pn,profile.toInt()) else null
                    usb{tv.scan(channels,mode)}
                },enabled=channels.size in 1..64 && channels.all{it in 1..6000000000L} &&
                    (!forced || profile.toIntOrNull() in 3..24)){Text("自动搜台 · ${channels.size} 频点")}
                OutlinedButton({open.launch(arrayOf("*/*"))}){Text("打开 TS")}
            }
        }
        if(tv.local.isNotEmpty()) {
            Text("本地 TS",style=MaterialTheme.typography.titleMedium)
            for(s in tv.local) TvRow(s,!r.busy){tv.play(s)}
            if(!r.busy) TextButton({tv.local=emptyList()}){Text("关闭本地列表")}
        }
        Text("电视节目 · ${tv.stations.size}",style=MaterialTheme.typography.titleMedium)
        if(tv.stations.isEmpty()) Text("连接 PlutoSDR 和 UHF 天线，选择区域开始搜台。只保存从节目表读到的电视服务。深圳可先试垂直极化，香港可试水平极化。")
        for(s in tv.stations) TvRow(s,!r.busy){usb{tv.play(s)}}
        if(tv.report.isNotEmpty()) {
            TextButton({results=!results}){Text("逐频结果 · ${tv.report.size}")}
            if(results || tv.scanning) for((hz,msg) in tv.report.toSortedMap())
                Text("${dialText(hz)} MHz · $msg",style=MaterialTheme.typography.bodySmall)
        }
        Text("10 MS/s · IQ 载荷 320 Mbps。建议使用稳定的高速局域网。信号、丢样和手机算力均会影响解调。AVS 系列可能无法播放。",style=MaterialTheme.typography.bodySmall)
        if(tv.stations.isNotEmpty() && !r.busy) TextButton({clear=true}){Text("清空已存节目")}
    }
}

@Composable
private fun TvRow(s:StationTv,enabled:Boolean,play:()->Unit) {
    val p=s.program
    Card(onClick=play,enabled=enabled && !p.pay,modifier=Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(14.dp),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
            Column(Modifier.weight(1f)) {
                Text(p.name,style=MaterialTheme.typography.titleMedium)
                Text((if(s.file==null)"${dialText(s.hz)} MHz · " else "")+"SID ${p.id} · ${p.codec}",style=MaterialTheme.typography.bodySmall)
            }
            Text(if(p.pay)"加密" else "播放",color=MaterialTheme.colorScheme.primary)
        }
    }
}
