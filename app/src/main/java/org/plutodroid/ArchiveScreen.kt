package org.plutodroid

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.*

private fun size(n:Long)=when {
    n>=1_000_000_000 -> "%.2f GB".format(n/1e9)
    n>=1_000_000 -> "%.2f MB".format(n/1e6)
    else -> "%.1f KB".format(n/1e3)
}

@Composable
private fun Options(r:Radio,used:Long,close:()->Unit,save:(Recording,Long)->Unit) {
    var mode by remember { mutableStateOf(r.recording) }
    var quota by remember { mutableLongStateOf(r.archive.quota) }
    AlertDialog(onDismissRequest=close,title={Text("录制与存储")},text={
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Recording.entries.forEach { m ->
                Row(Modifier.fillMaxWidth().clickable { mode=m }) {
                    RadioButton(mode==m,{mode=m})
                    Column(Modifier.padding(vertical=6.dp)) {
                        Text(m.title,style=MaterialTheme.typography.titleSmall)
                        Text(when(m) {
                            Recording.LOG -> "只存报文和接收参数"
                            Recording.SMART -> "成功解码后保存对应 IQ，合并相邻报文"
                            Recording.SIGNAL -> "额外捕获未解码的突发信号，可能误触发"
                            Recording.ALL -> "分段保存所有 IQ，约 10 秒一段"
                        },style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Text("IQ 上限 · ${size(quota)}")
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)){
                listOf(250L,1000L,5000L,10000L,20000L,50000L).forEach { mb ->
                    FilterChip(quota==mb*1000000,{quota=mb*1000000},{Text(if(mb<1000)"250 MB" else "${mb/1000} GB")})
                }
            }
            Text("实时 IQ 以 12 位无损保存，预录缓存 3 秒。超限时先清理最早的未收藏 IQ，保留报文。导入文件只存解码结果。")
            if(quota<used) Text("保存后立即清理超额的未收藏 IQ，无法撤销。",color=MaterialTheme.colorScheme.error)
        }
    },confirmButton={TextButton({save(mode,quota)}) {Text(if(quota<used)"清理并保存" else "保存")}},
        dismissButton={TextButton(close){Text("取消")}})
}

@Composable
fun ArchiveScreen(r:Radio) {
    val db=r.archive
    var clips by remember { mutableStateOf(r.archiveOrigin==7 || r.archiveOrigin==8 || r.archiveOrigin==9 || r.archiveOrigin==10 || r.archiveOrigin==12) }
    var stars by remember { mutableStateOf(false) }
    var page by remember { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    var data by remember { mutableStateOf<History?>(null) }
    var options by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var selection by remember { mutableStateOf<Entry?>(null) }
    val scope=rememberCoroutineScope()
    val date=remember { SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS",Locale.getDefault()) }
    val list=rememberLazyListState()
    fun work(action:()->String) {
        scope.launch {
            message=try { withContext(Dispatchers.IO){action()} }
                catch(e:Exception) { "操作失败 · ${e.message}" }
            revision++
        }
    }
    val jsonExport=rememberLauncherForActivityResult(CreateDocument("application/x-ndjson")) { uri ->
        if(uri!=null) work {
            checkNotNull(r.app.contentResolver.openOutputStream(uri)).bufferedWriter().use(db::export)
            "已导出全部报文"
        }
    }
    val iqExport=rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { uri ->
        val item=selection
        if(uri!=null && item!=null) work {
            checkNotNull(r.app.contentResolver.openOutputStream(uri)).buffered().use { out ->
                db.read(item.clip) { raw ->
                    // Left-align the 12 valid bits in standard signed CS16 little endian.
                    for(i in raw.indices step 2) {
                        val v=raw[i].toInt() and 255
                        raw[i+1]=((raw[i+1].toInt() shl 4) or (v ushr 4)).toByte()
                        raw[i]=(v shl 4).toByte()
                    }
                    out.write(raw)
                    true
                }
            }
            "已导出 CS16 · ${item.input} S/s"
        }
    }
    val picker=rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if(uri!=null) work { db.grant(uri); "目录授权成功" }
    }
    val location=remember(revision){db.location}
    if(location==null || data==null && message.isNotBlank()) {
        Text("内置存储 · PlutoDroid",style=MaterialTheme.typography.titleLarge)
        Text("请在内置存储的 Documents 中新建或选择 PlutoDroid 文件夹。报文、备注、收藏和原始 IQ 均写入所选目录。重新安装后选择同一目录即可恢复。")
        Text("共享文件可能含设备标识。请使用专用目录，避免在录制时改动文件。")
        Button({picker.launch(android.net.Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments"))}) { Text("选择 PlutoDroid 文件夹") }
        if(location==null) return
    }
    LaunchedEffect(clips,stars,page,revision) {
        try {
            val h=withContext(Dispatchers.IO){ db.list(clips,stars,page) }
            r.recording=db.mode
            if(page>0 && h.items.isEmpty()) page-- else data=h
        } catch(e:Exception) { message="读取失败 · ${e.message}" }
    }
    LaunchedEffect(clips,stars,page){ list.scrollToItem(0) }
    if(message.isNotBlank()) Text(message,style=MaterialTheme.typography.bodySmall)
    val h=data ?: run { if(message.isBlank()) LinearProgressIndicator(); return }
    val limit=db.quota
    if(options) Options(r,h.used,{options=false}) { m,q ->
        options=false
        work {
            db.configure(m,q)
            r.recording=m
            if(db.makeRoom(0)<0) "收藏已超出上限，新 IQ 将暂停保存" else "已保存"
        }
    }
    selection?.let { item ->
        val s=item.setup
        var note by remember(item.id) { mutableStateOf(item.note) }
        var star by remember(item.id) { mutableStateOf(item.star) }
        AlertDialog(onDismissRequest={selection=null},title={Text(if(item.json==null)"IQ #${item.id}" else "报文 #${item.id}")},text={
            Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text(date.format(Date(item.time)))
                val gainLabel=when {
                    s.source.startsWith("导入") -> "—"
                    s.rxDb!=null -> "${gainModes[s.rxMode] ?: s.rxMode} · ${dbText(s.rxDb)} dB"
                    s.gain!=null -> "手动 · ${s.gain} dB"
                    else -> "自动"
                }
                Text("${s.source} · ${dialText(s.hz)} MHz\n输入 ${item.input} S/s · 解码 ${s.rate} S/s\n增益 $gainLabel · 协议 ${s.protocol ?: "默认集"}")
                if(item.level!=null) Text("触发块峰值 ${item.level} dBFS")
                if(item.bytes>0) {
                    Text("IQ #${item.clip} · ${size(item.bytes)} · %.3f 秒".format(item.bytes/3.0/item.input))
                    Button({selection=null;r.openLab(item)},Modifier.fillMaxWidth()){Text("在信号实验室分析")}
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                        Button({selection=null;r.replay(item)}){Text("重新解码")}
                        OutlinedButton({iqExport.launch("pluto_${item.clip}_${s.hz}Hz_${item.input}Sps.cs16")}){Text("导出 IQ")}
                    }
                    OutlinedButton({selection=null;r.openPacket(item)},Modifier.fillMaxWidth()) {Text("进入 IQ 射频重放")}
                } else Text(if(item.clip>0)"IQ 已清理" else "未录制 IQ")
                FilterChip(star,{star=!star},{Text(if(star)"★ 已收藏 · 保护关联 IQ" else "☆ 收藏并保护 IQ")})
                OutlinedTextField(note,{note=it},label={Text("备注")})
                if(item.json!=null) SelectionContainer {Text(runCatching { JSONObject(item.json).toString(2) }.getOrDefault(item.json),fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)}
            }
        },confirmButton={TextButton({selection=null;work {db.edit(item.id,star,note);"已保存"}}){Text("保存")}},
            dismissButton={TextButton({selection=null}){Text("关闭")}})
    }
    Surface(color=MaterialTheme.colorScheme.secondaryContainer,shape=MaterialTheme.shapes.large) {
        Column(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp)) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                TextButton({options=true}) {Text("${r.recording.title} · 设置")}
                TextButton({jsonExport.launch("rtl433-history.jsonl")}){Text("导出全部报文")}
            }
            LinearProgressIndicator(progress={(h.used.toFloat()/limit).coerceIn(0f,1f)},modifier=Modifier.fillMaxWidth())
            Text("内置存储 / "+android.provider.DocumentsContract.getTreeDocumentId(location).substringAfter(':'),style=MaterialTheme.typography.bodySmall)
            Text("${h.clips} 段 IQ · ${size(h.used)} / ${size(limit)}",style=MaterialTheme.typography.bodySmall)
        }
    }
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        FilterChip(!clips,{clips=false;page=0},{Text("解码历史")})
        FilterChip(clips,{clips=true;page=0},{Text("IQ 片段")})
        FilterChip(stars,{stars=!stars;page=0},{Text("★ 收藏")})
    }
    if(h.items.isEmpty()) Text(if(stars)"暂无收藏" else if(clips)"暂无 IQ 片段。可在录制设置中选择触发方式。" else "暂无报文。接收或导入后，解码结果会自动保存在这里。")
    if(h.total>50) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        TextButton({page--},enabled=page>0){Text("上一页")}
        Text("${page+1} / ${(h.total+49)/50} · ${h.total} 条",Modifier.padding(top=12.dp))
        TextButton({page++},enabled=(page+1)*50<h.total){Text("下一页")}
    }
    LazyColumn(state=list,verticalArrangement=Arrangement.spacedBy(8.dp)) {
        items(h.items,key={it.id}) { e ->
            val json=remember(e.id){e.json?.let { runCatching { JSONObject(it) }.getOrNull() }}
            Card(onClick={if(r.archiveOrigin==12 && e.bytes>0) {r.extras.satEntry=e;r.page=12} else if(r.archiveOrigin==9 && e.bytes>0) r.openLab(e) else selection=e}) {
                Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(4.dp)){
                    val label=if(json!=null) json.optString("model","未知型号")+" · "+json.optString("id","—") else "IQ #${e.id} · ${size(e.bytes)}"
                    Text((if(e.star)"★ " else "")+label,style=MaterialTheme.typography.titleMedium)
                    Text(date.format(Date(e.time))+" · ${dialText(e.setup.hz)} MHz",style=MaterialTheme.typography.bodySmall)
                    val info=if(json==null) e.setup.source else if(e.bytes>0) "IQ #${e.clip}" else if(e.clip>0)"IQ 已清理" else e.setup.source
                    Text(info+if(json?.has("rssi")==true)" · RSSI ${json.optString("rssi")} dB" else "",color=MaterialTheme.colorScheme.primary)
                    if(e.note.isNotBlank()) Text(e.note,maxLines=2)
                }
            }
        }
    }
}
