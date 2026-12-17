package org.plutodroid

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.*
import androidx.compose.ui.window.Dialog
import kotlin.math.roundToInt

@Composable
private fun TuningDialog(t:Tuner, close:()->Unit) {
    val s=t.station
    var freq by remember {mutableStateOf(dialText(s.hz))}
    var converted by remember {mutableStateOf(s.shift!=0L)}
    var shift by remember {mutableStateOf(dialText(if(s.shift!=0L)s.shift else t.converter))}
    var error by remember {mutableStateOf("")}
    AlertDialog(onDismissRequest=close,title={Text("手动调谐")},text={
        Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            val keys=KeyboardOptions(keyboardType=KeyboardType.Decimal)
            OutlinedTextField(freq,{freq=it},label={Text("台频 MHz")},keyboardOptions=keys,singleLine=true)
            Row(verticalAlignment=Alignment.CenterVertically) {
                Switch(converted,{converted=it})
                Text("  外接上变频器")
            }
            if(converted) {
                OutlinedTextField(shift,{shift=it},label={Text("上变频偏移 MHz")},keyboardOptions=keys,singleLine=true)
                Text("硬件频率 = 台频 + 偏移。按实际模块填写，仅接收。")
            } else Text("当前板直收范围 70–6000 MHz。收听长波、中波和短波需外接上变频器。")
            if(error.isNotEmpty()) Text(error,color=MaterialTheme.colorScheme.error)
        }
    },dismissButton={TextButton(close){Text("取消")}},confirmButton={
        TextButton({
            try {
                val hz=dialHz(freq)
                val offset=if(converted) dialHz(shift) else 0L
                require(hz in 1..6000000000L && offset in 0..6000000000L && hz+offset in 70000000..6000000000L)
                if(converted && offset>0)t.rememberShift(offset)
                t.select(s.copy(hz=hz,shift=offset))
                close()
            } catch(_:Exception) {error="请输入有效台频及偏移，硬件频率须在 70–6000 MHz 内"}
        }) {Text("调谐")}
    })
}

@Composable
private fun Ptt(t:Tuner,tx:Double) {
    val s=t.station
    val ctx=LocalContext.current
    var confirm by remember(s){mutableStateOf(false)}
    var permissionError by remember(s){mutableStateOf(false)}
    val request=rememberLauncherForActivityResult(RequestPermission()) { granted ->
        permissionError=!granted
        if(granted) confirm=true
    }
    if(confirm) AlertDialog(onDismissRequest={confirm=false}, title={Text("启用本次对讲？")},
        text={Text("同频 NFM · ${dialText(s.hz)} MHz · TX ${dbText(tx)} dB\n当前频点和设备须获准发射。请先确认天线、滤波与当地许可条件。按住时使用麦克风，松开即停止，最长 30 秒。调频或离开页面后需要重新启用。")},
        confirmButton={TextButton({confirm=false;t.arm(s)}){Text("已确认，启用")}},
        dismissButton={TextButton({confirm=false}){Text("仅接收")}})
    if(!t.armed) {
        OutlinedButton({
            if(ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED) confirm=true
            else request.launch(Manifest.permission.RECORD_AUDIO)
        },Modifier.fillMaxWidth(),enabled=t.rxReady){Text("启用按键对讲")}
        if(permissionError) Text("对讲需要麦克风权限，仍可继续收听。")
    } else {
        val colors=MaterialTheme.colorScheme
        Surface(Modifier.fillMaxWidth().height(68.dp).pointerInput(s) {
            detectTapGestures(onPress={
                t.press()
                try {tryAwaitRelease()} finally {t.release()}
            })
        },shape=MaterialTheme.shapes.large,color=if(t.transmitting) colors.error else colors.tertiary) {
            Box(contentAlignment=Alignment.Center) {
                Text(when {
                    t.transmitting -> "正在发射 · 松开返回收听"
                    t.pressed -> "正在切换 · 请稍候"
                    else -> "按住说话"
                },style=MaterialTheme.typography.titleMedium)
            }
        }
        TextButton({t.disarm()}) { Text("关闭对讲") }
    }
}

@Composable
fun TunerScreen(r:Radio,usb:(()->Unit)->Unit) {
    val t=r.tuner
    val s=t.station
    val colors=MaterialTheme.colorScheme
    val listening=r.owner==5 && r.busy
    val controls=!t.pressed && !t.transmitting
    var edit by remember {mutableStateOf(false)}
    var choose by remember {mutableStateOf(false)}
    var stepMenu by remember {mutableStateOf(false)}
    DisposableEffect(t) {onDispose {t.disarm()}}
    if(edit) TuningDialog(t){edit=false}
    if(choose) Dialog(onDismissRequest={choose=false}) {
        Surface(shape=MaterialTheme.shapes.extraLarge) {
            LazyColumn(Modifier.heightIn(max=540.dp),contentPadding=PaddingValues(18.dp)) {
                item { Text("频段入口",style=MaterialTheme.typography.headlineSmall)
                    Text("预设用于快速调谐，实际电台因地区而异。",style=MaterialTheme.typography.bodySmall) }
                items(dialBands) { band ->
                    val hz=dialHz(band.mhz)
                    val converted=hz<70000000
                    Surface(onClick={
                        t.select(Station(hz,band.mode,if(converted)t.converter else 0),band.step)
                        choose=false
                        if(converted) edit=true
                    }) {
                        ListItem(headlineContent={Text(band.name)},supportingContent={
                            Text("${band.mhz} MHz · ${band.mode.name}"+if(converted)" · 需变频" else "")
                        })
                    }
                    HorizontalDivider()
                }
            }
        }
    }
    if(!r.busy) Row(horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        Button({usb {r.listen()}},Modifier.weight(1f)) {Text("开始收听")}
        OutlinedButton({usb {r.scanFm()}},Modifier.weight(1f)) {Text("FM 搜台")}
    }
    if(listening && s.canTalk) Ptt(t,r.rf[RfTool.TALK].tx)
    LazyColumn(verticalArrangement=Arrangement.spacedBy(8.dp),contentPadding=PaddingValues(bottom=24.dp)) {
        item {
            Surface(shape=MaterialTheme.shapes.extraLarge,color=colors.primaryContainer) {
                Column(Modifier.fillMaxWidth().padding(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {
                        Text(if(t.stereo)"FM · 立体声锁定" else if(s.mode==Demod.STEREO)"FM · 单声道" else s.mode.label,
                            style=MaterialTheme.typography.labelLarge)
                        TextButton({t.save()}){Text(if(s in t.favorites)"取消收藏" else "收藏")}
                    }
                    Text("${dialText(s.hz)} MHz",Modifier.clickable(enabled=controls){edit=true},
                        fontFamily=FontFamily.Monospace,fontSize=26.sp,fontWeight=FontWeight.Bold)
                    if(s.shift!=0L) Text("外接变频 +${dialText(s.shift)} · RX ${dialText(s.rf)} MHz")
                    Canvas(Modifier.fillMaxWidth().height(30.dp)) {
                        for(k in 0..40) {
                            val x=size.width*k/40
                            val major=k%5==0
                            drawLine(colors.onPrimaryContainer.copy(alpha=if(major).8f else .35f),
                                Offset(x,size.height),Offset(x,size.height*(if(major).35f else .7f)),2f)
                        }
                        drawLine(colors.tertiary,Offset(center.x,0f),Offset(center.x,size.height),3.dp.toPx())
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        TextButton({t.select(s.copy(hz=s.hz-t.step))},enabled=controls && s.hz>t.step && s.rf-t.step>=70000000){Text("−",fontSize=22.sp)}
                        Box {
                            TextButton({stepMenu=true},enabled=controls){Text("步进 ${t.step} Hz ▾")}
                            DropdownMenu(stepMenu,{stepMenu=false}) {
                                listOf(10,100,500,1000,5000,6250,8333,9000,10000,12500,25000,50000,100000,200000,1000000).forEach { n ->
                                    DropdownMenuItem(text={Text("$n Hz")},onClick={t.step=n;stepMenu=false})
                                }
                            }
                        }
                        TextButton({t.select(s.copy(hz=s.hz+t.step))},enabled=controls && s.rf+t.step<=6000000000L){Text("+",fontSize=22.sp)}
                    }
                    if (listening) {
                        LinearProgressIndicator(progress={((t.db+100)/100).coerceIn(0f,1f)},modifier=Modifier.fillMaxWidth())
                        Text("信道电平  ${t.db.roundToInt()} dBFS",style=MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if(t.candidates.isNotEmpty()) item {
            Text("FM 候选 · 点击调谐",style=MaterialTheme.typography.labelMedium)
            LazyRow(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                items(t.candidates) { hz ->
                    FilterChip(s.hz==hz && s.shift==0L,{
                        t.select(Station(hz,Demod.STEREO),100000)
                        if(!r.busy) usb { r.listen() }
                    },{Text(dialText(hz))},enabled=controls && (!r.busy || t.rxReady))
                }
            }
        }
        item {
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                OutlinedButton({choose=true},Modifier.weight(1f),enabled=controls){Text("选择频段")}
                OutlinedButton({edit=true},Modifier.weight(1f),enabled=controls){Text("输入频率")}
            }
            Text("解调模式",style=MaterialTheme.typography.titleSmall)
            Demod.entries.chunked(5).forEach { row ->
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(4.dp)){
                    row.forEach { mode ->
                        val label=if(mode==Demod.AM_WIDE)"AM+" else if(mode==Demod.STEREO)"ST" else mode.name
                        Surface(onClick={t.select(s.copy(mode=mode),mode.step)},enabled=controls,modifier=Modifier.weight(1f).padding(vertical=3.dp),
                            shape=MaterialTheme.shapes.medium,color=if(mode==s.mode)colors.primary else colors.surfaceContainerHigh) {
                            Box(Modifier.height(44.dp),contentAlignment=Alignment.Center){Text(label,style=MaterialTheme.typography.labelLarge)}
                        }
                    }
                }
            }
            if(s.mode==Demod.WFM||s.mode==Demod.STEREO) Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){
                Text("去加重")
                listOf(50,75).forEach { us -> FilterChip(s.us==us,{t.select(s.copy(us=us))},{Text("$us μs")}) }
            }
            Text("音量  ${(100*t.volume).roundToInt()}%")
            Slider(t.volume,{t.volume=it})
            Text(if(t.gate<=-100)"静噪关闭" else "静噪门限  ${t.gate.roundToInt()} dBFS")
            Slider(t.gate,{t.gate=it},valueRange=-100f..0f)
            Text("按键对讲仅在 NFM 直收 144.500–145.790 或 430.100–439.900 MHz 时可启用，须具备相应发射许可。",
                style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
        }
        if(t.favorites.isNotEmpty()) item { Text("我的收藏",style=MaterialTheme.typography.titleMedium) }
        items(t.favorites) { f ->
            OutlinedButton({t.select(f,f.mode.step)},Modifier.fillMaxWidth(),enabled=controls) {
                Text("${dialText(f.hz)} MHz · ${f.mode.label}"+if(f.shift!=0L)" · 变频" else "")
            }
        }
    }
}
