package org.plutodroid

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
private fun TxField(label:String,value:String,change:(String)->Unit,mod:Modifier=Modifier) {
    OutlinedTextField(value,change,mod,singleLine=true,label={Text(label)},
        keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal))
}

@Composable
fun PacketScreen(r:Radio,usb:(()->Unit)->Unit) {
    val item=r.txEntry
    var hz by remember(item){mutableStateOf(item?.let { dialText(it.setup.hz) } ?: r.frequency)}
    var coding by remember { mutableStateOf(Encoding.PPM) }
    var hex by remember { mutableStateOf(true) }
    var payload by remember { mutableStateOf("42 43 AC") }
    var width by remember { mutableStateOf("500") }
    var zero by remember { mutableStateOf("2000") }
    var one by remember { mutableStateOf("4000") }
    var deviation by remember { mutableStateOf("25000") }
    var gap by remember { mutableStateOf("6000") }
    var copies by remember { mutableStateOf("10") }
    val gain=r.rf[RfTool.DATA].tx
    var start by remember(item){mutableStateOf("0")}
    var duration by remember(item){mutableStateOf("")}
    var sensor by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<Transmission?>(null) }
    val pulse=coding==Encoding.PPM || coding==Encoding.PWM
    val parsed=runCatching {
        if(item!=null) {
            fun samples(ms:String):Long {
                val n=ms.trim().toBigDecimal()
                require(n.signum()>=0 && n<=100000.toBigDecimal()) { "时间超出范围" }
                return (n*item.input.toBigDecimal()).movePointLeft(3).toLong()
            }
            val offset=samples(start)
            val count=if(duration.isBlank()) minOf(item.bytes/3-offset,item.input*10L) else samples(duration)
            Transmission(item.setup.hz,gain,item,offset,count=count)
        } else {
            val bits=packetBits(payload,hex)
            val packet=Packet(bits,coding,width.toInt(),if(pulse) zero.toInt() else 0,
                if(pulse) one.toInt() else 0,if(coding==Encoding.FSK) deviation.toInt() else 0,
                gap.toInt(),copies.toInt())
            Transmission(dialHz(hz),gain,packet=packet)
        }
    }
    val plan=parsed.getOrNull()
    val scope=remember { mutableStateOf(true) }
    DisposableEffect(Unit){onDispose { scope.value=false }}
    LaunchedEffect(plan?.copy(gain=-60.0)) {
        if(!r.busy) {
            r.offlineResult=""
            if(r.owner==8) r.status=""
        }
    }
    if(sensor) {
        var id by remember { mutableStateOf("66") }
        var temp by remember { mutableStateOf("23.5") }
        val data=runCatching { temperatureHex(id.toInt(),temp.toBigDecimal().movePointRight(1).intValueExact()) }.getOrNull()
        AlertDialog(onDismissRequest={sensor=false},title={Text("构造温度数据")},text={
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Generic-Temperature · 24 位 · 电池字段 1")
                TxField("传感器 ID · 0–255",id,{id=it})
                OutlinedTextField(temp,{temp=it},singleLine=true,label={Text("温度 °C · 一位小数")})
                Text(data?.let {"HEX  $it"} ?: "请检查 ID 及温度范围（−204.8 到 204.7 °C）")
            }
        },confirmButton={TextButton({
            coding=Encoding.PPM;hex=true;payload=checkNotNull(data);width="500"
            zero="2000";one="4000";gap="6000";copies="10";sensor=false
        },enabled=data!=null){Text("填入构造器")}},dismissButton={TextButton({sensor=false}){Text("取消")}})
    }
    confirm?.let { pending ->
        AlertDialog(onDismissRequest={confirm=null},title={Text("确认单次射频发送？")},text={
            val label=pending.entry?.let {"IQ #${it.clip}"} ?: "${pending.packet!!.coding.label} · ${pending.packet.copies} 帧"
            Text("$label\n${dialText(pending.hz)} MHz · ${pending.rate} S/s\n%.3f 秒 · TX 增益 %s dB\n\n仅在授权频点测试自己的设备。请确认已连接合适的负载或屏蔽测试装置。发送会影响附近同频设备。".format(pending.count.toDouble()/pending.rate,dbText(pending.gain)))
        },confirmButton={TextButton({confirm=null;r.sendOnce(pending)}){Text("确认发送一次")}},
            dismissButton={TextButton({confirm=null}){Text("取消")}})
    }
    if(r.busy) return
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            FilterChip(item==null,{if(item!=null)r.openPacket()},{Text("构造数据")})
            FilterChip(item!=null,{r.openArchive(8)},{Text(if(item==null)"选择档案 IQ" else "更换 IQ #${item.clip}")})
        }
        if(item!=null) {
            Text("IQ #${item.clip} · $hz MHz",style=MaterialTheme.typography.titleLarge)
            Text("原始 ${item.input} S/s · %.3f ms".format(item.bytes/3.0/item.input*1000))
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                TxField("起点 ms",start,{start=it},Modifier.weight(1f))
                TxField("时长 ms",duration,{duration=it},Modifier.weight(1f))
            }
            Text("时长留空将重放剩余部分，最长 10 秒。将包含窗口内所有信号及噪声。",style=MaterialTheme.typography.bodySmall)
        } else {
            TxField("中心频率 MHz",hz,{hz=it},Modifier.fillMaxWidth())
            Row(Modifier.horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                Encoding.entries.forEach { m -> FilterChip(coding==m,{coding=m},{Text(m.label)}) }
            }
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                val bits=runCatching { packetBits(payload,hex) }.getOrNull()
                FilterChip(hex,{
                    if(!hex && bits!=null) payload=bits.chunked(4).joinToString(""){it.toInt(2).toString(16).uppercase()}
                    hex=true
                },{Text("HEX")},enabled=hex || bits==null || bits.length%4==0)
                FilterChip(!hex,{
                    if(hex && bits!=null) payload=bits.chunked(8).joinToString(" ")
                    hex=false
                },{Text("二进制")})
                TextButton({sensor=true}) { Text("温度模板") }
            }
            OutlinedTextField(payload,{payload=it},Modifier.fillMaxWidth(),label={Text("完整数据 · 高位在前")},maxLines=5)
            Text("包含前导与校验位，按输入位序发送。PPM 每帧末尾附加结束脉冲。",style=MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement=Arrangement.spacedBy(6.dp)) {
                TxField(when(coding) {
                    Encoding.PPM -> "高电平 μs"
                    Encoding.PWM -> "低电平 μs"
                    else -> "每位 μs"
                },width,{width=it},Modifier.weight(1f))
                if(pulse) {
                    TxField("0 · μs",zero,{zero=it},Modifier.weight(1f))
                    TxField("1 · μs",one,{one=it},Modifier.weight(1f))
                }
                if(coding==Encoding.FSK) TxField("频偏 ±Hz",deviation,{deviation=it},Modifier.weight(1f))
            }
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                TxField("帧间隔 μs",gap,{gap=it},Modifier.weight(1f))
                TxField("帧数 1–32",copies,{copies=it},Modifier.weight(1f))
            }
        }
        if(plan==null) {
            val error=parsed.exceptionOrNull()
            Text(if(error is NumberFormatException || error is ArithmeticException) "请输入有效的频率和时长" else error?.message ?: "请检查参数",color=MaterialTheme.colorScheme.error)
        } else {
            val label=plan.packet?.let { "${it.bits.length} 位 × ${it.copies} 帧" } ?: "${plan.count} 对 IQ"
            Text("$label · %.3f ms".format(plan.count*1000.0/plan.rate),color=MaterialTheme.colorScheme.primary)
            FilledTonalButton({r.previewPacket(plan)},Modifier.fillMaxWidth()){Text("本机试解码 · 不发射")}
            if(r.offlineResult.isNotEmpty()) SelectionContainer { Text(r.offlineResult,style=MaterialTheme.typography.bodySmall) }
            HorizontalDivider()
            if(packetChannel(plan.hz)) {
                Text("TX 增益 · ${dbText(gain)} dB · 右上角「射频」调整")
                OutlinedButton({usb { if(scope.value && r.page==8 && !r.busy) confirm=plan }},Modifier.fillMaxWidth()){
                    Text("检查并发送一次…")
                }
            } else Text("此频点仅支持离线试解码。")
            Text("台架测试范围为 314–316、433.05–434.79、863–870、902–928、2400–2483.5 MHz。请确认当地许可与设备适用范围。",style=MaterialTheme.typography.bodySmall)
        }
    }
}
