package org.plutodroid

import android.graphics.Bitmap
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*
import kotlin.math.*

private val mint=Color(0xff51e4c1)
private val gold=Color(0xffffc166)
private fun ms(samples:Long,rate:Int)="%.3f".format(samples*1000.0/rate)
private fun Float.one()="%.1f".format(this)

@Composable
fun LabScreen(r:Radio) {
    Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom=28.dp),
        verticalArrangement=Arrangement.spacedBy(10.dp)) {
        val entry=r.labEntry
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(entry?.let{"IQ #${it.clip} · ${dialText(it.setup.hz)} MHz"} ?: "离线分析",
                    style=MaterialTheme.typography.titleMedium)
                if(entry!=null) Text("${entry.input} S/s · ${ms(entry.bytes/3,entry.input)} ms",
                    style=MaterialTheme.typography.bodySmall)
            }
            Button({r.openArchive(9)},enabled=!r.busy){Text("选择档案")}
        }
        if(entry==null) {
            Text("从信号档案选择一段 IQ，或打开带 IQ 的解码记录。分析无需连接 PlutoSDR。")
            listOf("IQ 示波器" to "对照 I、Q、包络与瞬时频偏",
                "频谱瀑布图" to "定位载波和突发信号",
                "脉冲分析" to "调整门限，统计脉宽和间隔",
                "未知协议" to "提取候选帧，比较重复与变化位",
                "信号对比" to "固定参考窗口，跨档案对照包络和帧").forEach { (name,detail) ->
                OutlinedCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(name,style=MaterialTheme.typography.titleMedium)
                        Text(detail,style=MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        } else key(entry) { LabWindow(r,entry) }
    }
}

@Composable
private fun LabWindow(r:Radio,e:Entry) {
    val total=e.bytes/3
    if(total<1 || e.input<=0) { Text("IQ 片段为空或采样率无效"); return }
    val full=min(total,Int.MAX_VALUE.toLong()).toInt()
    var count by remember { mutableIntStateOf(full) }
    var start by remember { mutableLongStateOf(0) }
    var cursor by remember { mutableFloatStateOf(0.5f) }
    var tab by remember { mutableIntStateOf(if(r.labReference==null) 0 else 4) }
    var gate by remember { mutableStateOf<Float?>(null) }
    val point=start+((count-1)*cursor.toDouble()).roundToLong()
    fun window(n:Int,center:Long) {
        count=n.coerceIn(min(64,full),full)
        start=(center-count/2).coerceIn(0,total-count)
        cursor=((center-start).toDouble()/max(1,count-1)).toFloat().coerceIn(0f,1f)
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        listOf("示波器","瀑布图","脉冲","协议","对比").forEachIndexed { j,s ->
            Surface(onClick={tab=j},modifier=Modifier.weight(1f),shape=RoundedCornerShape(12.dp),
                color=if(tab==j) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent) {
                Box(Modifier.height(44.dp),contentAlignment=Alignment.Center) {
                    Text(s,style=MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        TextButton({window(count/4,point)},enabled=count>64){Text("放大")}
        TextButton({window(min(full.toLong(),count*4L).toInt(),point)},enabled=count<full){Text("缩小")}
        TextButton({window(full,full/2L)},enabled=count<full){Text("全段")}
        TextButton({window(count,(start-count/2).coerceAtLeast(0)+count/2)},enabled=start>0){Text("前移")}
        TextButton({window(count,min(total-count,start+count/2)+count/2)},enabled=start+count<total){Text("后移")}
    }
    Text("${ms(start,e.input)} – ${ms(start+count,e.input)} ms  ·  ${count} 点",
        style=MaterialTheme.typography.labelLarge)
    key(start,count) {
        var result by remember { mutableStateOf<Lab?>(null) }
        var failure by remember { mutableStateOf<String?>(null) }
        var progress by remember { mutableFloatStateOf(0f) }
        val offset=start
        val n=count
        LaunchedEffect(Unit) {
            try {
                result=withContext(Dispatchers.IO) {
                    val lab=Lab(n,e.input)
                    var read=0
                    r.archive.read(e.clip,offset,n) {
                        ensureActive()
                        lab.feed(it)
                        read+=it.size/4
                        progress=read.toFloat()/n
                        true
                    }
                    lab.finish()
                }
            } catch(ex:CancellationException) { throw ex }
            catch(ex:Exception) { failure=ex.message ?: "无法读取 IQ" }
        }
        val lab=result
        when {
            failure!=null -> Text("读取失败 · $failure，请重新选择档案")
            lab==null -> LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth())
            else -> {
                val move:(Float)->Unit={cursor=it.coerceIn(0f,1f)}
                val time="游标 ${ms(point,e.input)} ms"
                when(tab) {
                    0 -> {
                        ScopeView(lab,cursor,time,move)
                        SliceExport(r,e,offset,n)
                    }
                    1 -> SpectrumView(lab,e.setup.hz,cursor,time,move)
                    else -> {
                        val pulses by produceState<Pulses?>(null,lab,gate) {
                            val threshold=gate
                            value=withContext(Dispatchers.Default){ Pulses(lab,threshold) }
                        }
                        val p=pulses
                        if(p==null) LinearProgressIndicator()
                        else {
                            if(tab==2) PulseView(p,cursor,time,move,gate,e,offset){gate=it}
                            else if(tab==3) ProtocolView(p,offset) { f ->
                                val pad=max(1,(f.end-f.start)/12)
                                window(f.end-f.start+2*pad,offset+f.start+(f.end-f.start)/2)
                                tab=0
                            }
                            else CompareView(r,e,p,offset)
                        }
                    }
                }
                if(tab<3) Text("点按图表移动游标，放大时以游标为中心。",style=MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable
private fun Plot(height:Int,select:(Float,Float)->Unit,content:DrawScope.()->Unit) {
    val tap by rememberUpdatedState(select)
    Canvas(Modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(12.dp))
        .background(Color(0xff0a1627)).pointerInput(Unit) {
            detectTapGestures { tap(it.x/size.width,it.y/size.height) }
        }) {
        for(j in 1..9) {
            val x=size.width*j/10
            drawLine(Color(0xff23334a),Offset(x,0f),Offset(x,size.height))
        }
        for(j in 1..3) {
            val y=size.height*j/4
            drawLine(Color(0xff31415a),Offset(0f,y),Offset(size.width,y))
        }
        content()
    }
}

private fun DrawScope.marker(x:Float) {
    drawLine(Color.White,Offset(size.width*x,0f),Offset(size.width*x,size.height),2f)
}

private fun DrawScope.trace(t:Trace,scale:Float,base:Float,color:Color) {
    val path=Path()
    for(j in t.low.indices) {
        if(!t.low[j].isFinite()) continue
        val x=size.width*j/max(1,t.low.lastIndex)
        val y=size.height*(base-t.low[j]/scale)
        if(j==0) path.moveTo(x,y) else path.lineTo(x,y)
        path.lineTo(x,size.height*(base-t.high[j]/scale))
    }
    drawPath(path,color,style=androidx.compose.ui.graphics.drawscope.Stroke(1.5f))
}

@Composable
private fun ScopeView(l:Lab,c:Float,time:String,move:(Float)->Unit) {
    val x=(((l.count-1)*c.toDouble()).roundToLong()*l.width/l.count).toInt()
    val j=(c*(l.count-1)/l.step).toInt().coerceAtMost(l.levels.lastIndex)
    val peak=remember(l){max(1f,l.envelope.high.max())}
    fun range(t:Trace)=if(t.low[x]==t.high[x]) t.low[x].toInt().toString()
        else "${t.low[x].toInt()}…${t.high[x].toInt()}"
    Text("$time  ·  ${l.levels[j].one()} dBFS")
    Text("I 青  ${range(l.i)}     Q 橙  ${range(l.q)}",style=MaterialTheme.typography.labelLarge)
    Plot(150,{u,_->move(u)}) {
        trace(l.i,peak*2.1f,0.5f,mint)
        trace(l.q,peak*2.1f,0.5f,gold.copy(alpha=0.8f))
        marker(c)
    }
    Text("包络  ·  峰值 ${l.peakDb.one()} dBFS")
    Plot(86,{u,_->move(u)}) { trace(l.envelope,peak*1.1f,0.96f,mint); marker(c) }
    Text("瞬时频偏  ·  ${l.phaseTrace.low[x].roundToInt()} Hz")
    Plot(86,{u,_->move(u)}) { trace(l.phaseTrace,l.rate.toFloat(),0.5f,gold); marker(c) }
    Text("每列相位差取矢量平均。范围 ±${l.rate/2} Hz，低电平时相位读数不稳定。",style=MaterialTheme.typography.bodySmall)
}

@Composable
private fun SpectrumView(l:Lab,hz:Long,c:Float,time:String,move:(Float)->Unit) {
    val s=l.spectrum
    val top=remember(s){s.peaks.indices.maxBy{s.peaks[it]}}
    var bin by remember(s){mutableIntStateOf(top)}
    val ceiling=max(-40f,s.peaks[top])
    val floor=ceiling-60
    fun dial(b:Int)=dialText(hz+((b-s.bins/2)*l.rate.toDouble()/s.bins).roundToLong())
    val image=remember(s) {
        val colors=listOf(0xff081325,0xff143675,0xff087e9b,0xff38dbb4,0xffffd36c,0xffff6745).map{Color(it)}
        val palette=IntArray(256) {
            val t=it/51f
            val k=min(4,t.toInt())
            lerp(colors[k],colors[k+1],t-k).toArgb()
        }
        val rgb=IntArray(s.pixels.size){palette[((s.pixels[it]-floor)*255/60).toInt().coerceIn(0,255)]}
        Bitmap.createBitmap(rgb,s.bins,s.rows,Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    val peak=remember(s){Trace(s.bins).also{t->s.peaks.forEachIndexed{b,v->t.add(b,v-floor)}}}
    val row=min(s.rows-1,(c*s.rows).toInt())
    fun pick(x:Float) { bin=(x*s.bins).toInt().coerceIn(0,s.bins-1) }
    Text("峰值保持  ·  ${dial(top)} MHz  ·  ${s.peaks[top].one()} dBFS")
    Plot(100,{u,_->pick(u)}) { trace(peak,64f,0.97f,mint); marker(bin.toFloat()/s.bins) }
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
        Text(dial(0)); Text("MHz"); Text(dial(s.bins))
    }
    Plot(210,{u,v->pick(u);move(v)}) {
        drawImage(image,dstSize=IntSize(size.width.roundToInt(),size.height.roundToInt()),filterQuality=FilterQuality.None)
        marker(bin.toFloat()/s.bins)
        drawLine(Color.White,Offset(0f,c*size.height),Offset(size.width,c*size.height))
    }
    Text("$time  ·  ${dial(bin)} MHz\n行峰值 ${s.pixels[row*s.bins+bin].one()} dBFS")
    Text("时间向下 · 蓝→红 ${floor.one()} 至 ${ceiling.one()} dBFS\nHann 窗 · FFT ${s.bins} 点 · 间隔 ${(l.rate.toFloat()/s.bins).one()} Hz。长片段抽样显示，短突发可能遗漏。",style=MaterialTheme.typography.bodySmall)
}

@Composable
private fun PulseView(p:Pulses,c:Float,time:String,move:(Float)->Unit,manual:Float?,entry:Entry,offset:Long,set:(Float?)->Unit) {
    val l=p.lab
    var level by remember(p){ mutableFloatStateOf(p.gate.coerceIn(-99f,3f)) }
    val current=(c*(l.count-1)/l.step).toInt().coerceAtMost(l.levels.lastIndex)
    Text("$time · ${l.levels[current].one()} dBFS")
    val levels=remember(l) {
        Trace(min(l.levels.size,960)).also { t ->
            l.levels.forEachIndexed{j,v->t.add((j.toLong()*t.low.size/l.levels.size).toInt(),v+100)}
        }
    }
    Plot(136,{u,_->move(u)}) {
        trace(levels,106f,0.99f,mint)
        val y=size.height*(0.99f-(level+100)/106)
        drawLine(gold,Offset(0f,y),Offset(size.width,y),3f)
        marker(c)
    }
    Plot(56,{u,_->move(u)}) {
        val dx=size.width/l.levels.size
        val path=Path()
        path.moveTo(0f,size.height*0.8f)
        for(edge in p.edges) {
            val x=edge.start*dx
            path.lineTo(x,size.height*0.8f)
            path.lineTo(x,size.height*0.2f)
            path.lineTo(x+edge.high*dx,size.height*0.2f)
            path.lineTo(x+edge.high*dx,size.height*0.8f)
        }
        if(!p.truncated) path.lineTo(size.width,size.height*0.8f)
        drawPath(path,gold,style=androidx.compose.ui.graphics.drawscope.Stroke(2f))
        marker(c)
    }
    Row(verticalAlignment=Alignment.CenterVertically) {
        Text("门限 ${level.one()} dBFS",Modifier.weight(1f))
        TextButton({set(null)},enabled=manual!=null){Text("自动")}
    }
    Slider(level,{level=it},valueRange=-99f..3f,onValueChangeFinished={set(level)})
    Text("${p.edges.size} 个脉冲 · 时间步长 ${p.unit.toFloat().one()} µs")
    SubExport(p,entry,offset)
    if(p.truncated) Text("仅统计前 20,000 个脉冲，请放大后检查。")
    val hit=p.edges.lastOrNull{it.start<=current}
    if(hit!=null) Text("游标前最近脉冲  高 ${(hit.high*p.unit).roundToInt()} µs / 低 ${(hit.low*p.unit).roundToInt()} µs")
    if(p.edges.isEmpty()) Text("未找到脉冲，试着调低门限或缩小分析范围。")
    Row(horizontalArrangement=Arrangement.spacedBy(16.dp)) {
        listOf("高电平" to p.high,"低电平" to p.low).forEach { (title,groups) ->
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                Text(title,style=MaterialTheme.typography.titleSmall)
                for((duration,n) in groups) {
                    Text("${(duration*p.unit).roundToInt()} µs × $n",style=MaterialTheme.typography.bodySmall)
                    LinearProgressIndicator(progress={n.toFloat()/groups.first().second},modifier=Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun ProtocolView(p:Pulses,offset:Long,focus:(LabFrame)->Unit) {
    val tones=p.tones
    Text(when {
        tones!=null -> "双频峰 · 可能为 2-FSK"
        p.separation>=8 && p.edges.size>=3 -> "幅度切换 · 可能为 OOK / ASK"
        else -> "调制方式未确定"
    },style=MaterialTheme.typography.titleMedium)
    if(tones!=null) Text("频偏约 ${tones.first} / ${tones.second} Hz，间距 ${tones.second-tones.first} Hz。双载波也可能产生双峰。")
    Text("电平差 ${p.separation.one()} dB · 门限 ${p.gate.one()} dBFS · ${p.edges.size} 个脉冲")
    if(p.truncated) Text("只分析前 20,000 个脉冲。")
    if(p.candidates.isEmpty()) Text("没有可靠的脉宽或间隔编码候选。请在脉冲页检查门限，或放大到单次发射。")
    for(bits in p.candidates) {
        var group by remember(bits){mutableIntStateOf(0)}
        val occurrences=bits.groups[group]
        val ref=occurrences.first().code
        var index by remember(bits,group){mutableIntStateOf(0)}
        val frame=occurrences[index]
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
                Text("${bits.encoding} · ${bits.rows.size} 个候选帧",style=MaterialTheme.typography.titleMedium)
                Text("按${if(bits.encoding=="PWM") "高电平" else "低电平"}时长分组 · 分界约 ${bits.split.roundToInt()} µs")
                Pager("分组",group,bits.groups.size){group=it}
                Text("${ref.length} 位 · 出现 ${occurrences.size} 次"+if('?' in ref)" · 含未决位" else "")
                Pager("出现",index,occurrences.size){index=it}
                OutlinedButton({focus(frame)}) {
                    Text("查看波形 · ${ms(offset+frame.start,p.lab.rate)} ms")
                }
                if(index>0) Text("距上次 ${ms((frame.start-occurrences[index-1].start).toLong(),p.lab.rate)} ms")
                if(occurrences.size==1) Text("该分组只出现一次，可信度较低。")
                if(bits.encoding=="PWM") Text("保留帧尾高电平，末位可能是结束脉冲。",style=MaterialTheme.typography.bodySmall)
                SelectionContainer {
                    Column(verticalArrangement=Arrangement.spacedBy(6.dp)) {
                        Text(ref,fontFamily=FontFamily.Monospace)
                        Text("HEX  ${bits.hex(ref)}",fontFamily=FontFamily.Monospace)
                        bits.rows.distinct().filter{it!=ref}.take(5).forEach { row ->
                            val diff=row.indices.filter{it>=ref.length || row[it]!=ref[it]}.map{it+1}
                            Text(if(row.length!=ref.length) "长度不同 · ${row.length} 位" else
                                "差异位（相对当前组，从 1 起）${diff.take(16).joinToString()}"+if(diff.size>16)"…" else "")
                            Text(row,fontFamily=FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
    Text("按长间隔分帧，短记 0、长记 1，? 表示不匹配。HEX 高位在前，方括号保留未转换位。帧边界、极性和编码均为推测，未验证协议或校验码。",style=MaterialTheme.typography.bodySmall)
}

@Composable
private fun Pager(title:String,index:Int,count:Int,select:(Int)->Unit) {
    if(count<=1) return
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,
        verticalAlignment=Alignment.CenterVertically) {
        TextButton({select(index-1)},enabled=index>0){Text("上一个")}
        Text("$title ${index+1} / $count",style=MaterialTheme.typography.labelLarge)
        TextButton({select(index+1)},enabled=index+1<count){Text("下一个")}
    }
}

@Composable
private fun CompareView(r:Radio,e:Entry,p:Pulses,offset:Long) {
    val a=r.labReference
    val b=remember(e,p,offset){LabSnapshot(e.clip,offset,e.setup.hz,p)}
    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Button({r.labReference=b}){Text(if(a==null)"固定当前窗口为 A" else "用 B 替换 A")}
        if(a!=null) TextButton({r.labReference=null}){Text("清除 A")}
    }
    if(a==null) {
        Text("固定 A 后，从上方选择另一段 IQ，或移动时间窗口作为 B。参考仅在当前应用会话中保留。")
        return
    }
    fun label(s:LabSnapshot)="IQ #${s.clip} · %.3f ms 起 · %.3f ms".format(s.startMs,s.durationMs)
    Text("A 青  ${label(a)}\nB 橙  ${label(b)}",style=MaterialTheme.typography.bodyMedium)
    if(a.clip==b.clip && a.start==b.start && a.durationMs==b.durationMs)
        Text("当前为同一窗口。点「选择档案」换一段 IQ，或放大后移动窗口。")
    var relative by remember{mutableStateOf(false)}
    Row(verticalAlignment=Alignment.CenterVertically) {
        Text("包络 · 起点对齐",Modifier.weight(1f))
        FilterChip(relative,{relative=!relative},{Text("按时长归一")})
    }
    val duration=max(a.durationMs,b.durationMs)
    val scale=maxOf(a.envelope.max(),b.envelope.max(),1f)
    Canvas(Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(12.dp)).background(Color(0xff0a1627))) {
        fun line(s:LabSnapshot,color:Color) {
            val path=Path()
            val width=size.width*if(relative) 1f else (s.durationMs/duration).toFloat()
            for((i,v) in s.envelope.withIndex()) {
                val x=width*i/max(1,s.envelope.lastIndex)
                val y=size.height*(0.95f-v/scale*0.9f)
                if(i==0) path.moveTo(x,y) else path.lineTo(x,y)
            }
            drawPath(path,color,style=androidx.compose.ui.graphics.drawscope.Stroke(3f))
        }
        line(a,mint)
        line(b,gold.copy(alpha=0.8f))
    }
    Text(if(relative)"0 – 100% · 两段各自拉伸" else "0 – %.3f ms · 共用时间轴".format(duration),
        style=MaterialTheme.typography.bodySmall)
    @Composable fun metric(name:String,left:String,right:String) {
        Row(Modifier.fillMaxWidth()) {
            for(v in listOf(name,left,right)) Text(v,Modifier.weight(1f),style=MaterialTheme.typography.bodySmall)
        }
    }
    metric("测量","A","B")
    metric("频峰 MHz",a.peakHz?.let(::dialText) ?: "—",b.peakHz?.let(::dialText) ?: "—")
    metric("峰值 dBFS",a.peak.one(),b.peak.one())
    metric("门限 dBFS",a.gate.one(),b.gate.one())
    metric("脉冲数",a.pulseCount.toString(),b.pulseCount.toString())
    metric("常见脉宽 µs",a.widths.joinToString(),b.widths.joinToString())
    if(a.truncated || b.truncated) Text("脉冲统计最多取前 20,000 个。")
    val pairs=a.candidates.mapNotNull { left ->
        b.candidates.find{it.encoding==left.encoding}?.let{left to it}
    }
    if(pairs.isEmpty()) Text("没有同一编码的候选帧，仍可比较包络和脉宽。")
    for((left,right) in pairs) key(left,right) { FrameComparison(left,right) }
}

@Composable
private fun FrameComparison(left:Bits,right:Bits) {
    var i by remember{mutableIntStateOf(0)}
    var j by remember{mutableIntStateOf(0)}
    val a=left.groups[i]
    val b=right.groups[j]
    val diff=FrameDiff(a.first().code,b.first().code)
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text("${left.encoding} · 按首位对齐",style=MaterialTheme.typography.titleMedium)
            Pager("A 组",i,left.groups.size){i=it}
            Pager("B 组",j,right.groups.size){j=it}
            Text("A ${diff.a.length} 位 × ${a.size} 次   B ${diff.b.length} 位 × ${b.size} 次")
            Text("变化 ${diff.changed.size} / ${diff.overlap-diff.unknown} 可判定位 · 未决 ${diff.unknown} · 未配对 ${diff.extra}")
            val accent=MaterialTheme.colorScheme.error
            SelectionContainer {
                Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                    for(start in 0 until max(diff.a.length,diff.b.length) step 16) {
                        for((name,code) in listOf("A" to diff.a,"B" to diff.b)) {
                            Text(androidx.compose.ui.text.buildAnnotatedString {
                                append("$name ")
                                for(k in start until min(start+16,code.length)) {
                                    if(k>start && k%4==0) append(" ")
                                    if(k in diff.changed) pushStyle(androidx.compose.ui.text.SpanStyle(color=accent))
                                    append(code[k])
                                    if(k in diff.changed) pop()
                                }
                            },fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    if(diff.changed.isNotEmpty()) Text("变化位（从 1 起） "+diff.changed.joinToString{(it+1).toString()})
                }
            }
            Text("按候选帧顺序逐位比较。帧边界或极性不同也会产生差异。",style=MaterialTheme.typography.bodySmall)
        }
    }
}
