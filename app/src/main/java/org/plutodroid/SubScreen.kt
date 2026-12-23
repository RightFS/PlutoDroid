package org.plutodroid

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.*

@Composable
fun SubExport(p:Pulses,entry:Entry,offset:Long) {
    val hz=entry.setup.hz
    val resolver=LocalContext.current.contentResolver
    val scope=rememberCoroutineScope()
    var status by remember{mutableStateOf("")}
    val save=rememberLauncherForActivityResult(CreateDocument("application/octet-stream")){ uri ->
        if(uri!=null) scope.launch {
            status=try {
                withContext(Dispatchers.IO) {
                    val data=Sub(hz,"FuriHalSubGhzPresetOok650Async",p).render()+
                        "# PlutoDroid IQ ${entry.clip} start=$offset count=${p.lab.count} rate=${entry.input} gate=${p.gate}\n"
                    checkNotNull(resolver.openOutputStream(uri)).bufferedWriter().use{it.write(data)}
                }
                "已导出 RAW 时序"
            } catch(e:Exception) { "导出失败 · ${e.message}" }
        }
    }
    if(hz in 1..999999999 && p.edges.isNotEmpty() && !p.truncated) {
        OutlinedButton({save.launch("IQ_${entry.clip}_${offset}_${p.lab.count}_${hz}.sub")}){Text("导出 .sub · OOK RAW")}
        Text("按当前门限取整到微秒，不含前导静默、相位或载波频偏。",style=MaterialTheme.typography.bodySmall)
    }
    if(status.isNotEmpty()) Text(status)
}

@Composable
fun SubScreen(r:Radio) {
    var data by remember {mutableStateOf<Sub?>(null)}
    var status by remember{mutableStateOf("")}
    val scope=rememberCoroutineScope()
    val open=rememberLauncherForActivityResult(OpenDocument()){uri ->
        if(uri!=null) scope.launch {
            data=null
            status="读取中…"
            try {
                data=withContext(Dispatchers.IO) {
                    checkNotNull(r.app.contentResolver.openInputStream(uri)).bufferedReader().use { input ->
                        val buf=CharArray(8192)
                        val text=StringBuilder()
                        while(true) {
                            val n=input.read(buf)
                            if(n<0) break
                            require(text.length+n<=1048576){"文件过大"}
                            text.append(buf,0,n)
                        }
                        Sub.parse(text.toString())
                    }
                }
                status=""
            } catch(e:Exception) {status="读取失败 · ${e.message}"}
        }
    }
    Fields {
        Text("支持 RAW、BinRAW 时序和已知协议文件的参数查看。仅做离线分析。")
        Button({open.launch(arrayOf("*/*"))},enabled=!r.busy){Text("选择 .sub 文件")}
        Text("从 IQ 导出请进入「信号实验室 → 脉冲」，适用于低于 1 GHz 的 OOK 信号。")
        if(status.isNotEmpty()) Text(status)
        data?.let { sub ->
            val t=sub.timings
            Text("${dialText(sub.hz)} MHz · ${t.edges.size} 个脉冲\n${sub.preset}")
            Text("协议 ${sub.protocol} · "+sub.metadata.entries.joinToString{"${it.key} ${it.value}"})
            if(t.edges.isEmpty()) {
                Text("协议文件不含 RAW 时序，仅展示参数。")
                return@let
            }
            if(sub.protocol=="BinRAW") Text("按 TE 还原时序，略去起始低电平。")
            key(sub){ EditSub(sub) }
            Text("高电平 µs × 次数\n"+t.high.joinToString{"${it.first} × ${it.second}"})
            Text("低电平 µs × 次数\n"+t.low.joinToString{"${it.first} × ${it.second}"})
            val guesses=remember(t){listOfNotNull(t.decode(true),t.decode(false))}
            if(guesses.isEmpty()) Text("未识别到稳定编码")
            for(g in guesses) {
                Text("${g.encoding} 候选 · ${g.frames.size} 帧 · 最常见 ${g.common.value} 次")
                SelectionContainer {Text(g.common.key+"\nHEX "+g.hex(g.common.key))}
            }
            Text("前 32 组脉冲（µs）")
            SelectionContainer {Text(t.edges.take(32).joinToString("  "){"${it.high} / -${it.low}"})}
        }
    }
}

@Composable
private fun EditSub(sub:Sub) {
    var edit by remember{mutableStateOf(false)}
    var freq by remember{mutableStateOf(dialText(sub.hz))}
    var scale by remember{mutableStateOf("100")}
    var message by remember{mutableStateOf("")}
    val resolver=LocalContext.current.contentResolver
    val scope=rememberCoroutineScope()
    val save=rememberLauncherForActivityResult(CreateDocument("application/octet-stream")){uri ->
        if(uri!=null) scope.launch {
            message=try {
                withContext(Dispatchers.IO) {
                    val ratio=scale.toDouble()/100
                    require(ratio in 0.1..10.0){"时长比例应在 10–1000%"}
                    val t=Timings(ratio,1,Int.MAX_VALUE)
                    t.edges.addAll(sub.timings.edges)
                    val raw=Sub(dialHz(freq),sub.preset,t).render()
                    Sub.parse(raw)
                    checkNotNull(resolver.openOutputStream(uri)).bufferedWriter().use{it.write(raw)}
                }
                "已另存 RAW"
            } catch(e:Exception) {e.message ?: "导出失败"}
        }
    }
    if(!sub.preset.contains("Custom")) {
        OutlinedButton({edit=!edit}){Text("编辑并另存 RAW")}
        if(edit) {
            Field("频率 MHz",freq){freq=it}
            Field("时长比例 %",scale){scale=it}
            Button({save.launch("edited.sub")}){Text("保存副本")}
            if(message.isNotBlank()) Text(message)
        }
    }
}

@Composable
fun SliceExport(r:Radio,e:Entry,offset:Long,n:Int) {
    var message by remember{mutableStateOf("")}
    val scope=rememberCoroutineScope()
    val save=rememberLauncherForActivityResult(CreateDocument("application/octet-stream")){uri ->
        if(uri!=null) scope.launch {
            message=try {
                withContext(Dispatchers.IO) {
                    checkNotNull(r.app.contentResolver.openOutputStream(uri)).buffered().use { out ->
                        r.archive.read(e.clip,offset,n){raw ->
                            ensureActive()
                            for(j in raw.indices step 2) {
                                val x=raw[j].toInt() and 255
                                raw[j+1]=((raw[j+1].toInt() shl 4) or (x ushr 4)).toByte()
                                raw[j]=(x shl 4).toByte()
                            }
                            out.write(raw)
                            true
                        }
                    }
                }
                "已导出 $n 个采样点"
            } catch(e:Exception){e.message ?: "导出失败"}
        }
    }
    OutlinedButton({save.launch("IQ_${e.clip}_${offset}_${e.setup.hz}Hz_${e.input}Sps.cs16")}){Text("导出当前窗口 · CS16")}
    if(message.isNotBlank()) Text(message)
}
