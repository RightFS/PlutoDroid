package org.plutodroid

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

@Composable
fun RawScreen(r:Radio,usb:(()->Unit)->Unit) {
    val store=r.archive
    val ready=remember {store.location!=null}
    var bytes by remember { mutableLongStateOf(-1L) }
    var error by remember { mutableStateOf("") }
    LaunchedEffect(r.busy,r.rawRolling) {
        if(ready && !r.busy) try {
            bytes=withContext(Dispatchers.IO) {
                store.prepare()
                minOf(store.quota-store.used(),store.usableSpace-128000000).coerceAtLeast(0)
            }
        } catch(e:Exception) { error=e.message ?: "读取档案失败" }
    }
    if(r.busy) {
        if(r.owner==7) {
            Text(if(r.rawRolling)"循环录制 · 超额时清理最早未收藏 IQ" else "保护已有片段 · 配额用完自动停止")
            Text("锁屏可继续录制。停止后在信号档案查看 IQ。")
        } else Text("等待当前任务停止…")
        return
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)) {
        Text("固定频点采集 · 无需协议解码",style=MaterialTheme.typography.titleMedium)
        OutlinedTextField(r.rawFrequency,{r.rawFrequency=it},Modifier.fillMaxWidth(),singleLine=true,
            keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Decimal),label={Text("中心频率 MHz")})
        r.limits?.let { Text("设备范围 ${dialText(it.first)} – ${dialText(it.last)} MHz",style=MaterialTheme.typography.bodySmall) }
        Text("采样率 · 预计每分钟占用")
        listOf(500000,1000000,2000000,4000000).chunked(2).forEach { rates ->
            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                rates.forEach { rate ->
                    FilterChip(r.rawRate==rate,{r.rawRate=rate},{Text("${dialText(rate.toLong())} MS/s · ${rate*180/1000000} MB")},Modifier.weight(1f))
                }
            }
        }
        Surface(shape=MaterialTheme.shapes.large,color=MaterialTheme.colorScheme.secondaryContainer) {
            Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Text("约 ±${r.rawRate/2500} kHz · 12 位无损 IQ")
                if(bytes>=0) Text("不覆盖可录约 %.1f 分钟 · 上限 %.2f GB".format(bytes/(r.rawRate*180.0),store.quota/1e9))
                Text("按目标速率估算。实际采样率以录制时为准。",style=MaterialTheme.typography.bodySmall)
            }
        }
        Row(verticalAlignment=Alignment.CenterVertically) {
            Text("允许循环覆盖未收藏 IQ",Modifier.weight(1f))
            Switch(r.rawRolling,{r.rawRolling=it})
        }
        if(r.rawRolling) Text("超出配额将删除最早未收藏的 IQ，包括其他录制和本次较早的片段。",color=MaterialTheme.colorScheme.error)
        if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
        Button({if(ready) usb {r.startRaw()} else r.openArchive(7)},Modifier.fillMaxWidth(),
            enabled=!ready || bytes>=0 && (bytes>0 || r.rawRolling) && error.isEmpty()) {
            Text(if(!ready)"先授权共享目录" else "开始 RAW 录制")
        }
        OutlinedButton({r.openArchive(7)},Modifier.fillMaxWidth()){Text("查看 IQ 片段与存储设置")}
        Text("每约 10 秒保存一段。仅记录当前窗口，无法同时覆盖其他频点。",style=MaterialTheme.typography.bodySmall)
    }
}
