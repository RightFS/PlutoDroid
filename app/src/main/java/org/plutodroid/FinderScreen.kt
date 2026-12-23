package org.plutodroid

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.util.Locale

private fun mhz(hz: Long) = String.format(Locale.US,"%.3f",hz/1e6)
private fun compact(hz: Long) = mhz(hz).trimEnd('0').trimEnd('.')
private fun Band.caption() = "${compact(low)} – ${compact(high)} MHz"

@Composable
private fun BandPicker(r: Radio, usb: (() -> Unit) -> Unit, dismiss: () -> Unit) {
    val limits = r.limits
    var tab by remember { mutableIntStateOf(0) }
    var low by remember { mutableStateOf(compact(r.band.low)) }
    var high by remember { mutableStateOf(compact(r.band.high)) }
    var error by remember { mutableStateOf("") }
    fun select(b: Band) {
        r.chooseBand(if (limits == null) b else b.clip(limits))
        dismiss()
    }
    AlertDialog(onDismissRequest=dismiss,title={ Text("选择频段") },text={
        Column(Modifier.heightIn(max=440.dp)) {
            Text(limits?.let { "设备范围  ${compact(it.first)} – ${compact(it.last)} MHz" } ?: "尚未读取设备范围")
            TextButton({usb {r.checkRange()}},enabled=!r.busy) { Text(if(r.busy) "读取中…" else "读取设备范围") }
            if (r.status.startsWith("操作失败")) Text(r.status,color=MaterialTheme.colorScheme.error,maxLines=2)
            PrimaryTabRow(selectedTabIndex=tab) {
                listOf("常用","分段","自定义").forEachIndexed { i,title ->
                    Tab(tab==i,{tab=i},text={Text(title)})
                }
            }
            if (tab==2) Column(Modifier.verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                Spacer(Modifier.height(2.dp))
                val keys = KeyboardOptions(keyboardType=KeyboardType.Decimal)
                OutlinedTextField(low,{low=it},singleLine=true,keyboardOptions=keys,label={Text("起始 MHz")})
                OutlinedTextField(high,{high=it},singleLine=true,keyboardOptions=keys,label={Text("结束 MHz")})
                if (error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
                Button({
                    try {
                        fun hz(s:String) = s.trim().toBigDecimal().movePointRight(6).longValueExact()
                        val a=hz(low)
                        val b=hz(high)
                        if (a<0 || b-a<10000 || b<a) error="请输入至少 0.01 MHz 的有效范围"
                        else if (limits!=null && (a !in limits || b !in limits)) error="请在设备范围内选择"
                        else select(Band("自定义",a,b))
                    } catch (_: Exception) { error="请输入有效的 MHz 数值" }
                },enabled=!r.busy) { Text("使用此范围") }
            } else if (tab==1 && limits==null) {
                Text("连接 Pluto 后点击上方「读取设备范围」，即可查看连续分段。",Modifier.padding(top=14.dp))
            } else LazyColumn {
                val bands = if (tab==0) quickBands else sections(checkNotNull(limits))
                items(bands) { option ->
                    val available = limits==null || option.high>limits.first && option.low<limits.last
                    val label = if (tab==0) option.label else option.caption()
                    Surface(onClick={select(option)},enabled=available && !r.busy,
                        color=if (r.band==option) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent) {
                        Column(Modifier.fillMaxWidth().padding(horizontal=10.dp,vertical=12.dp)) {
                            Text(label,style=MaterialTheme.typography.titleSmall)
                            if (tab==0) Text(if (available) option.caption() else "超出设备范围",style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    },confirmButton={
        TextButton({ limits?.let {select(Band("全频",it.first,it.last))} },enabled=limits!=null && !r.busy) { Text("选择全频") }
    },dismissButton={TextButton(dismiss){Text("取消")}})
}

@Composable
fun FinderScreen(r: Radio, usb: (() -> Unit) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val peak = r.latest
    val band = r.band
    fun record(hz:Long) {
        if(r.busy) r.stop=true
        r.rawFrequency=dialText(hz)
        r.rawOrigin=4
        r.page=7
    }
    if (picking) BandPicker(r,usb) {picking=false}
    if (!r.busy) {
        OutlinedButton({picking=true; if (r.limits==null && (r.endpoint.isNotBlank() || r.app.pluto()!=null || (BuildConfig.DEBUG && r.app.bridgeKey().exists()))) usb {r.checkRange()}},Modifier.fillMaxWidth()) { Text("${band.label}  ·  ${band.caption()}   ▾") }
        Button({usb {r.findFrequency()}},Modifier.fillMaxWidth()) { Text("开始扫频") }
    }
    LazyColumn(verticalArrangement=Arrangement.spacedBy(12.dp),contentPadding=PaddingValues(bottom=24.dp)) {
        item {
            Surface(shape=MaterialTheme.shapes.extraLarge,color=colors.primaryContainer) {
                Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                    Text(if (r.busy) band.caption() else "最近峰值",style=MaterialTheme.typography.labelLarge)
                    Text((peak?.let {mhz(it.hz)} ?: "—")+" MHz",style=MaterialTheme.typography.headlineLarge,fontWeight=FontWeight.SemiBold)
                    Text(when {
                        peak != null -> "高于噪声 ${peak.aboveNoise} dB"
                        r.busy && r.owner==4 && r.status.startsWith("正在记录") -> "请等待背景采集完成"
                        r.busy && r.owner==4 && r.newOnly -> "可以按键 · 等待新增信号"
                        r.newOnly && r.spectrum.isNotEmpty() -> "未捕获新增信号"
                        r.newOnly -> "开始后先松开按键，等待提示"
                        else -> "显示当前频谱与历史峰值"
                    })
                    if(peak!=null && (!r.busy || r.owner==4)) {
                        FilledTonalButton({ record(peak.hz) }) {
                            Text(if(r.busy) "停止扫频并带入 RAW" else "用 RAW 录制此频点")
                        }
                    }
                    Canvas(Modifier.fillMaxWidth().height(90.dp)) {
                        for (k in 0..4) {
                            val y=size.height*k/4
                            drawLine(colors.onPrimaryContainer.copy(alpha=.13f),Offset(0f,y),Offset(size.width,y))
                        }
                        fun x(hz:Long) = size.width*((hz-band.low).toDouble()/band.width).toFloat()
                        fun plot(points:List<Float>,held:Boolean) {
                            if(points.isEmpty()) return
                            val path=Path()
                            points.forEachIndexed { n,db ->
                                val px=size.width*(n+.5f)/points.size
                                val py=size.height*(1f-(db/60).coerceIn(0f,1f))
                                if(n==0) path.moveTo(px,py) else path.lineTo(px,py)
                            }
                            drawPath(path,if(held) colors.tertiary.copy(alpha=.5f) else colors.primary,style=Stroke(1.4.dp.toPx()))
                        }
                        plot(r.heldSpectrum,true)
                        plot(r.spectrum,false)
                        if(peak!=null) drawLine(colors.tertiary,Offset(x(peak.hz),0f),Offset(x(peak.hz),size.height),2.dp.toPx())
                        if(r.busy && r.stepHz in band.low..band.high)
                            drawLine(colors.onPrimaryContainer,Offset(x(r.stepHz),0f),Offset(x(r.stepHz),size.height))
                    }
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                        Text(compact(band.low)); Text("MHz"); Text(compact(band.high))
                    }
                }
            }
        }
        if (!r.busy) item {
            Text("检测模式",style=MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                FilterChip(!r.newOnly,{r.newOnly=false},{Text("全部信号")})
                FilterChip(r.newOnly,{r.newOnly=true},{Text("仅新增")})
            }
            Text("触发门限 · 高于噪声",style=MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                listOf(14,18,24).forEach { db -> FilterChip(r.sensitivity==db,{r.sensitivity=db},{Text("$db dB")}) }
            }
        }
        item {
            Text("最强频点  ${r.peaks.size}    ${r.sweepTime}",style=MaterialTheme.typography.titleMedium)
            Text(if (band.width>900000) "逐段循环扫描，短按可能漏检。请重复按键，或停止后点击「细扫」缩小范围。"
                else "持续监听。按键后查看峰值，可带入 rtl_433 或 RAW 录制。",
                color=colors.onSurfaceVariant,style=MaterialTheme.typography.bodySmall)
        }
        items(r.peaks) { p ->
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${mhz(p.hz)} MHz",fontWeight=FontWeight.Medium)
                    Text("+${p.aboveNoise} dB · %.1f 秒".format(p.tick/1000.0),style=MaterialTheme.typography.bodySmall)
                }
                TextButton({
                    r.chooseBand(Band("细扫",p.hz-400000,p.hz+400000).clip(checkNotNull(r.limits)))
                },enabled=!r.busy){Text("细扫")}
                TextButton({r.frequency=dialText(p.hz);r.page=1},enabled=!r.busy){Text("rtl_433")}
                TextButton({record(p.hz)},enabled=!r.busy || r.owner==4){Text("RAW")}
            }
            HorizontalDivider()
        }
    }
}
