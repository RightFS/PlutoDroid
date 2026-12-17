package org.plutodroid

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

private fun Double.db()=dbText(this)+" dB"
private fun GainRange.caption()="${dbText(min)} 至 ${max.db()} · 步进 ${step.db()}"

@Composable
fun MeterLine(r:Radio) {
    val rf=r.rf
    val current=rf.current ?: return
    val rx=rf.rx
    if(rf.transmitting) Text("TX 增益 · ${rf.tx?.db()}",style=MaterialTheme.typography.bodySmall)
    else if(rx!=null && current!=RfTool.DATA) {
        val over=rf.meter.label
        val note=if(rx.limited)" · 已按频点调整" else ""
        Text("RX ${rx.gain.db()} · ${gainModes[rx.mode] ?: rx.mode}$note",
            style=MaterialTheme.typography.bodySmall)
        if(over.isNotBlank()) Text(over,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Adjust(label:String,text:String,range:GainRange,change:(String)->Unit) {
    val value=text.toDoubleOrNull()?.takeIf { it.isFinite() }
    val valid=value!=null && range.accepts(value)
    val point=range.snap(value ?: range.min)
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        OutlinedButton({change(dbText(range.snap(point-range.step)))},enabled=point>range.min,
            contentPadding=PaddingValues(0.dp),modifier=Modifier.width(42.dp)){Text("−")}
        OutlinedTextField(text,change,Modifier.weight(1f),singleLine=true,isError=!valid,
            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Ascii),
            label={Text(label)},suffix={Text("dB")})
        OutlinedButton({change(dbText(range.snap(point+range.step)))},enabled=point<range.max,
            contentPadding=PaddingValues(0.dp),modifier=Modifier.width(42.dp)){Text("+")}
    }
    Slider(point.toFloat(),{change(dbText(range.snap(it.toDouble())))},
        valueRange=range.min.toFloat()..range.max.toFloat(),enabled=range.min<range.max)
    Text(range.caption(),style=MaterialTheme.typography.bodySmall,
        color=if(valid) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
}

@Composable
fun RfPanel(r:Radio,usb:(()->Unit)->Unit,initial:RfTool,close:()->Unit) {
    val rf=r.rf
    var tool by remember { mutableStateOf(initial) }
    var menu by remember { mutableStateOf(false) }
    val caps=rf.caps
    val saved=rf[tool]
    var mode by remember(tool){mutableStateOf(saved.mode)}
    var rx by remember(tool){mutableStateOf(dbText(saved.rx))}
    var tx by remember(tool){mutableStateOf(dbText(saved.tx))}
    val receive=tool!=RfTool.DATA
    val manual=receive && mode=="manual"
    val validRx=!receive || (mode=="keep" && tool==RfTool.TEST) ||
        (mode in caps.modes && (!manual || rx.toDoubleOrNull()?.let(caps.rx::accepts)==true))
    val validTx=!tool.tx || tx.toDoubleOrNull()?.let{it<=0 && caps.tx.accepts(it)}==true
    val colors=MaterialTheme.colorScheme
    Dialog(onDismissRequest=close) {
        Surface(shape=MaterialTheme.shapes.extraLarge) {
            Column(Modifier.fillMaxWidth().padding(18.dp),verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                    Text("射频参数",style=MaterialTheme.typography.titleLarge)
                    Box {
                        TextButton({menu=true}){Text("${tool.title} ▾")}
                        DropdownMenu(menu,{menu=false}) {
                            RfTool.entries.forEach { choice ->
                                DropdownMenuItem(text={Text(choice.title)},onClick={tool=choice;menu=false})
                            }
                        }
                    }
                }
                Column(Modifier.weight(1f,fill=false).verticalScroll(rememberScrollState()),
                    verticalArrangement=Arrangement.spacedBy(7.dp)) {
                    Surface(shape=MaterialTheme.shapes.large,color=colors.secondaryContainer) {
                        Column(Modifier.fillMaxWidth().padding(12.dp)) {
                            Text(when {
                                caps.hz==0L -> "参考范围 · 尚未读取设备"
                                r.busy && rf.current!=null -> "${rf.current?.title} · 接收本振 ${dialText(caps.hz)} MHz"
                                else -> "上次读取 · 接收本振 ${dialText(caps.hz)} MHz"
                            },style=MaterialTheme.typography.labelMedium)
                            val last=rf.rx
                            if(last!=null) Text("RX ${last.gain.db()} · ${gainModes[last.mode] ?: last.mode}")
                            rf.tx?.let { Text("设备 TX 读数 ${it.db()}") }
                            if(r.busy && rf.meter.label.isNotEmpty()) Text(rf.meter.label,color=colors.error)
                            if(!r.busy) TextButton({usb {r.refreshRf()}}) { Text("读取设备范围与增益") }
                            if(r.status.startsWith("操作失败")) Text(r.status,color=colors.error)
                        }
                    }
                    if(receive) {
                        Text("接收增益",style=MaterialTheme.typography.titleMedium)
                        if(tool==RfTool.TEST) FilterChip(mode=="keep",{mode="keep"},{Text("沿用设备当前设置")})
                        caps.modes.chunked(2).forEach { pair ->
                            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)){
                                pair.forEach { key ->
                                    FilterChip(mode==key,{mode=key},{Text(gainModes[key] ?: key)},Modifier.weight(1f))
                                }
                            }
                        }
                        if(manual) Adjust("RX",rx,caps.rx){rx=it}
                        else Text(caps.rx.caption(),style=MaterialTheme.typography.bodySmall)
                        Text("切换频点时重新读取范围，手动增益超限会就近调整。",style=MaterialTheme.typography.bodySmall)
                    }
                    if(tool.tx) {
                        Text("发射增益",style=MaterialTheme.typography.titleMedium)
                        Adjust("TX",tx,caps.tx){tx=it}
                        Text("越接近 0 dB 输出越强。实际功率未标定。保存不会发射。",style=MaterialTheme.typography.bodySmall)
                        if((tx.toDoubleOrNull() ?: -90.0)>-30) Text("高于 −30 dB，请核对负载、衰减和许可条件。",color=colors.error)
                    }
                    if(tool==RfTool.TALK) Text("用于支持按键对讲的 NFM 直收频点。",style=MaterialTheme.typography.bodySmall)
                    if(tool==RfTool.RADIO) Text("用于收音机和 FM 搜台，对讲频点单独设置。",style=MaterialTheme.typography.bodySmall)
                }
                Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
                    TextButton({
                        val defaults=tool.defaults()
                        mode=defaults.mode;rx=dbText(defaults.rx);tx=dbText(defaults.tx)
                    }){Text("重置")}
                    TextButton(close){Text("取消")}
                    Button({
                        rf.save(tool,RfProfile(mode,rx.toDoubleOrNull()?.takeIf(caps.rx::accepts) ?: saved.rx,
                            tx.toDoubleOrNull()?.takeIf(caps.tx::accepts) ?: saved.tx))
                        close()
                    },enabled=validRx && validTx && !rf.transmitting){Text("应用")}
                }
            }
        }
    }
}
