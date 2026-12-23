package org.plutodroid

import android.app.PendingIntent
import android.content.*
import android.hardware.usb.UsbManager
import android.os.*
import android.widget.Toast
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.*
import androidx.compose.ui.unit.*
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread
import kotlin.math.*

private val titles = listOf("PlutoDroid", "rtl_433", "硬件测试", "设备信息", "通用扫频", "收音机与对讲", "信号档案", "RAW 连续录制", "信号重放与构造", "信号实验室", "多频监听", "连接与吞吐", "卫星接收", "Flipper .sub", "地面电视")
class MainActivity : ComponentActivity() {
    private val radio by viewModels<Radio>()
    private val permission = "org.plutodroid.USB"
    private var pending: (() -> Unit)? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val task = pending ?: return
            pending = null
            if (pluto()?.let { getSystemService(UsbManager::class.java).hasPermission(it) } == true) task()
            else radio.status = "USB 未授权，请重试"
        }
    }
    private fun withUsb(task: () -> Unit) {
        if(endpoint().isNotBlank()) return task()
        val dev = pluto()
        val manager = getSystemService(UsbManager::class.java)
        if (dev == null || manager.hasPermission(dev)) return task()
        pending = task
        manager.requestPermission(dev, PendingIntent.getBroadcast(this, 0, Intent(permission).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ContextCompat.registerReceiver(this,receiver,IntentFilter(permission),ContextCompat.RECEIVER_NOT_EXPORTED)
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) { Toolbox(radio, ::withUsb) }
        }
    }
    override fun onPause() {
        if(radio.owner==8) radio.stop=true
        radio.tuner.disarm()
        super.onPause()
    }
    override fun onStop() {
        if (!isChangingConfigurations && radio.owner!=7) radio.stop = true
        super.onStop()
    }
    override fun onDestroy() { unregisterReceiver(receiver); super.onDestroy() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Toolbox(r: Radio, usb: (() -> Unit) -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val page = r.page
    val homeScroll=rememberScrollState()
    var panel by remember {mutableStateOf<RfTool?>(null)}
    panel?.let { RfPanel(r,usb,it){panel=null} }
    fun back() { if(page==8 || (page==14 && r.owner==14)) r.stop=true; r.tuner.disarm(); r.page = when(page) { 6 -> r.archiveOrigin; 7 -> r.rawOrigin; 8 -> 1; 9 -> r.labOrigin; else -> 0 } }
    BackHandler(page != 0) { back() }
    val save = rememberLauncherForActivityResult(CreateDocument("application/x-ndjson")) { uri ->
        if (uri != null) {
            val records = r.events
            thread {
                val ok = runCatching {
                    checkNotNull(context.contentResolver.openOutputStream(uri)).bufferedWriter().use { out ->
                        records.asReversed().forEach { out.appendLine(it.raw) }
                    }
                }.isSuccess
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(context, if (ok) "已导出 ${records.size} 条" else "导出失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(titles[page],fontWeight=FontWeight.SemiBold) },
            navigationIcon = { if (page != 0) TextButton(onClick = ::back) { Text("返回") } },
            actions = {
                val tool=rfTool(page,r.tuner.station.canTalk)
                if(tool!=null || page==0) TextButton({
                    r.tuner.disarm()
                    panel=if(r.busy && (page==r.owner || page==0)) r.rf.current ?: tool ?: RfTool.RTL else tool ?: RfTool.RTL
                },enabled=!r.rf.transmitting && !r.tuner.pressed && !(r.busy && r.owner==8)){Text("射频")}
                if (page == 1 && r.events.isNotEmpty()) TextButton({ save.launch("rtl433.jsonl") }) { Text("导出") } })
    }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val width = Modifier.widthIn(max=720.dp).fillMaxWidth().padding(horizontal=20.dp)
            if (page == 0) Column(width.verticalScroll(homeScroll),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                var attached by remember { mutableStateOf(context.pluto() != null) }
                DisposableEffect(context) {
                    val watcher = object : BroadcastReceiver() {
                        override fun onReceive(c: Context, intent: Intent) { attached = c.pluto() != null }
                    }
                    val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                    filter.addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
                    ContextCompat.registerReceiver(context,watcher,filter,ContextCompat.RECEIVER_NOT_EXPORTED)
                    onDispose { context.unregisterReceiver(watcher) }
                }
                val bridge = BuildConfig.DEBUG && context.bridgeKey().exists() && !attached
                Surface(shape=MaterialTheme.shapes.extraLarge,color=colors.primaryContainer) {
                    Column(Modifier.fillMaxWidth().padding(22.dp), verticalArrangement=Arrangement.spacedBy(10.dp)) {
                        Text(if(r.endpoint.isNotBlank()) "TCP   /   IIOD" else if (bridge) "MAC   /   USB IIO" else "USB   /   IIO", style=MaterialTheme.typography.labelLarge, letterSpacing=2.sp)
                        Text(if (attached || bridge || r.endpoint.isNotBlank()) "PlutoSDR" else "连接 PlutoSDR",style=MaterialTheme.typography.headlineMedium)
                        Canvas(Modifier.fillMaxWidth().height(60.dp)) {
                            for (j in 0..79) {
                                val t = j / 79f
                                val a = 4f + 22f * (sin(t*12f).pow(6)) + 76f * exp(-((t-.55f)*18f).pow(2))
                                drawLine(colors.onPrimaryContainer.copy(alpha=.76f),Offset(t*size.width,size.height*.5f-a*size.height/200),
                                    Offset(t*size.width,size.height*.5f+a*size.height/200),size.width/150,StrokeCap.Round)
                            }
                        }
                        Text(when {
                            r.busy -> r.status
                            r.endpoint.isNotBlank() -> r.endpoint
                            bridge -> "调试桥已配置 · 点击读取设备"
                            attached -> "已检测到 USB 设备"
                            else -> "使用 OTG 数据线连接，或导入 IQ 文件"
                        })
                        Row {
                            FilledTonalButton({ r.page=3; usb { r.inspect() } },enabled=!r.busy) { Text("读取设备信息") }
                            TextButton({r.page=11}){Text("连接设置")}
                        }
                    }
                }
                val descriptions = listOf("", "接收无线传感器广播，回放 IQ 文件", "检查 IIO 通信与采样吞吐量",
                    "浏览设备、通道和硬件属性", "全频扫描、分段搜索与快速测频", "广播 FM、航空 AM、单边带与按键对讲", "", "锁定频点，持续保存原始 IQ", "", "查看 IQ 波形、频谱瀑布与脉冲编码", "轮询频点，按门限触发 IQ 录制", "USB 或局域网 IIOD，测试采样吞吐", "寻星角度、中频频谱与 DVB-S/S2 解调", "导入 RAW 脉冲时序并分析编码", "DTMB 自动搜台、深港预设与节目播放")
                val sections=mapOf(5 to "无线电与录制",9 to "信号分析",11 to "连接与设备")
                listOf(5,14,4,1,7,10,12,9,13,11,2,3).forEach { tool ->
                    sections[tool]?.let { Text(it,Modifier.padding(top=12.dp),style=MaterialTheme.typography.titleMedium) }
                    Surface(onClick={if(tool==9) r.labOrigin=0; if(tool==7) r.rawOrigin=0; r.page=tool}, shape=MaterialTheme.shapes.large,color=colors.surfaceContainerLow) {
                        Row(Modifier.fillMaxWidth().padding(18.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                            Surface(shape=CircleShape,color=colors.secondaryContainer) {
                                Text(listOf("","IQ","RX","I/O","Hz","FM","","REC","","DSP","MON","IP","SAT","SUB","TV")[tool],Modifier.padding(13.dp),fontFamily=FontFamily.Monospace)
                            }
                            Column(Modifier.weight(1f)) {
                                Text(titles[tool],style=MaterialTheme.typography.titleMedium)
                                Text(descriptions[tool],style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                            }
                            Text("›",fontSize=24.sp)
                        }
                    }
                }
                if (r.busy) Button({r.tuner.disarm();r.stop=true}) { Text("停止") }
            } else Column(width,verticalArrangement=Arrangement.spacedBy(12.dp)) {
                if ((r.owner == page || r.busy) && r.status.isNotEmpty()) Surface(shape=MaterialTheme.shapes.large,color=colors.secondaryContainer) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        if (r.source.isNotBlank()) Text(r.source,style=MaterialTheme.typography.labelMedium)
                        Text(r.status, fontWeight=FontWeight.Medium)
                        if (r.metrics.isNotBlank()) Text(r.metrics,style=MaterialTheme.typography.bodySmall)
                        if(r.busy) MeterLine(r)
                        if (r.busy && r.owner == 4 && r.progress > 0f) LinearProgressIndicator(progress={r.progress},modifier=Modifier.fillMaxWidth())
                        else if (r.busy && page!=14) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                }
                if (r.busy) Button({r.tuner.disarm();r.stop=true},Modifier.fillMaxWidth()) { Text("停止") }
                when(page) {
                    1 -> Receive(r,usb)
                    2 -> {
                        Text("连续采样 10 秒", style=MaterialTheme.typography.headlineSmall)
                        Text("沿用当前 RX 参数，检查控制通道、采样速率、零值和削顶比例。测试期间不会发射。")
                        Button({usb {r.test()}},Modifier.fillMaxWidth(),enabled=!r.busy) { Text("开始测试") }
                    }
                    3 -> Properties(r,usb)
                    4 -> FinderScreen(r,usb)
                    5 -> TunerScreen(r,usb)
                    6 -> ArchiveScreen(r)
                    7 -> RawScreen(r,usb)
                    8 -> PacketScreen(r,usb)
                    9 -> LabScreen(r)
                    10 -> MonitorScreen(r,usb)
                    11 -> LinkScreen(r,usb)
                    12 -> SatelliteScreen(r,usb)
                    13 -> SubScreen(r)
                    14 -> TvScreen(r,usb)
                }
            }
        }
    }
}

@Composable
private fun Properties(r: Radio, usb: (() -> Unit) -> Unit) {
    var query by remember { mutableStateOf("") }
    Button({usb {r.inspect()}},Modifier.fillMaxWidth(),enabled=!r.busy) { Text("刷新设备树") }
    OutlinedTextField(query,{query=it},Modifier.fillMaxWidth(),singleLine=true,label={Text("搜索属性或值")})
    LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp)) {
        items(r.nodes) { node ->
            OutlinedCard(onClick={usb {r.inspect(node)}},enabled=!r.busy) {
                Column(Modifier.fillMaxWidth().padding(12.dp)) {
                    Text(node.name,style=MaterialTheme.typography.titleMedium)
                    Text("${node.id}  ·  ${node.attrs.size} 个属性   ›")
                }
            }
        }
        val map = if (r.values.isEmpty()) r.details else r.values
        items(map.entries.filter { it.toString().contains(query,true) }) { pair ->
            SelectionContainer {
                Column(Modifier.padding(vertical=6.dp)) {
                    Text(pair.key,style=MaterialTheme.typography.labelMedium,color=MaterialTheme.colorScheme.primary)
                    Text(pair.value.ifEmpty { "—" },fontFamily=FontFamily.Monospace,fontSize=14.sp)
                }
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun Receive(r: Radio, usb: (() -> Unit) -> Unit) {
    var settings by remember { mutableStateOf(false) }
    var raw by remember { mutableStateOf(false) }
    var format by remember { mutableStateOf("cs16") }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri -> if (uri != null) r.decode(uri,format) }
    if (!r.busy) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween, verticalAlignment=Alignment.CenterVertically) {
            Text("${r.frequency} MHz",style=MaterialTheme.typography.headlineSmall)
            TextButton({settings=true}) { Text("接收设置") }
        }
        val center = r.frequency.toDoubleOrNull()
        val span = r.liveRate * 0.4 / 1e6
        if (center != null && center.isFinite()) Text(
            String.format(java.util.Locale.US, "实时接收约 %.3f – %.3f MHz",center-span,center+span),
            style=MaterialTheme.typography.bodyMedium, color=MaterialTheme.colorScheme.primary)
        Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Button({if(r.archive.location==null) r.openArchive(1) else usb {r.decode()}},Modifier.weight(1f)) { Text("开始接收") }
            OutlinedButton({if(r.archive.location==null) r.openArchive(1) else picker.launch(arrayOf("*/*"))},Modifier.weight(1f)) { Text("导入 $format") }
        }
    }
    if(r.storageWarning.isNotBlank()) Text(r.storageWarning,color=MaterialTheme.colorScheme.error)
    if(!r.busy) Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        TextButton({r.openArchive(1)}){Text("档案与录制设置")}
        FilledTonalButton({r.openPacket()}){Text("重放与构造")}
    }
    if (settings) AlertDialog(onDismissRequest={settings=false},title={Text("接收设置")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(r.frequency,{r.frequency=it},singleLine=true,label={Text("频率 MHz")})
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                listOf("433.92","315","345","868","915").forEach { f ->
                    FilterChip(r.frequency==f,{r.frequency=f},{Text(f)})
                }
            }
            Text("实时解码范围 · 相对中心频率")
            listOf(250000,500000,1000000,2000000).chunked(2).forEach { rates ->
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    rates.forEach { rate ->
                        FilterChip(r.liveRate==rate,{ r.liveRate=rate },
                            { Text("±${rate/2500} kHz") },modifier=Modifier.weight(1f))
                    }
                }
            }
            Text("推荐 ±200 kHz。范围越宽，越容易受到其他信号干扰。",style=MaterialTheme.typography.bodySmall)
            Text("接收增益请在右上角「射频」中设置。",style=MaterialTheme.typography.bodySmall)
            OutlinedTextField(r.protocol,{r.protocol=it},singleLine=true,label={Text("协议编号 · 留空使用默认集")})
            Text("IQ 文件格式 · 250 kS/s")
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf("cs16","cu8").forEach { f -> FilterChip(format==f,{format=f},{Text(f)}) }
            }
        }
    },confirmButton={TextButton({settings=false}) { Text("完成") }})
    val devices = remember(r.events) { r.events.distinctBy { it.key } }
    PrimaryTabRow(selectedTabIndex=if(raw) 1 else 0) {
        Tab(!raw,{raw=false},text={Text("设备  ${devices.size}")})
        Tab(raw,{raw=true},text={Text("报文  ${r.count}")})
    }
    if (r.events.isEmpty()) Text("暂无报文。可接收实时信号，或导入 250 kS/s 的交织 IQ 文件。",color=MaterialTheme.colorScheme.onSurfaceVariant)
    if (r.count>5000) Text("本页仅显示最近 5000 条，完整历史请查看档案")
    LazyColumn(verticalArrangement=Arrangement.spacedBy(10.dp)) {
        items(if(raw) r.events else devices,key={it.seq}) { event ->
            var expanded by remember { mutableStateOf(false) }
            Card(onClick={expanded=!expanded}) {
                Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                    Text(event.model,style=MaterialTheme.typography.titleLarge)
                    val json = event.json
                    Text("ID ${json.optString("id","—")}   ·   通道 ${json.optString("channel","—")}   ·   #${event.seq}")
                    if (!raw) {
                        val labels = mapOf("temperature_C" to " °C","humidity" to " %","wind_avg_km_h" to " km/h","pressure_kPa" to " kPa")
                        val fields = labels.filterKeys { json.has(it) }.map { (k,u) -> json.optString(k)+u }
                        if (fields.isNotEmpty()) Text(fields.joinToString("    "),style=MaterialTheme.typography.titleMedium)
                    }
                    if (raw || expanded) SelectionContainer { Text(json.toString(2),fontFamily=FontFamily.Monospace,fontSize=13.sp) }
                }
            }
        }
    }
}
