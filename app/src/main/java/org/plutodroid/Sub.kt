package org.plutodroid

import kotlin.math.roundToInt

class Sub @JvmOverloads constructor(val hz:Long,val preset:String,val timings:Timings,
    val protocol:String="RAW",val metadata:Map<String,String> = emptyMap()) {
    fun render():String=buildString {
        require(hz in 1..999999999 && timings.edges.isNotEmpty()){"需要低于 1 GHz 的有效脉冲"}
        appendLine("Filetype: Flipper SubGhz RAW File")
        appendLine("Version: 1")
        appendLine("Frequency: $hz")
        appendLine("Preset: $preset")
        appendLine("Protocol: RAW")
        var n=0
        fun add(v:Int) {
            if(n%512==0) append("RAW_Data:")
            append(" $v")
            if(++n%512==0) appendLine()
        }
        for((i,p) in timings.edges.withIndex()) {
            add((p.high*timings.unit).roundToInt().coerceAtLeast(1))
            if(p.low>0 || i<timings.edges.lastIndex) add(-(p.low*timings.unit).roundToInt().coerceAtLeast(1))
        }
        if(n%512!=0) appendLine()
    }
    companion object {
        fun parse(text:String):Sub {
            val fields=mutableMapOf<String,String>()
            val bits=StringBuilder()
            val times=ArrayList<Int>()
            val space=Regex("\\s+")
            for(line in text.removePrefix("\uFEFF").lineSequence()) {
                if(line.startsWith("# PlutoDroid IQ ")) fields["来源"]=line.removePrefix("# PlutoDroid ").take(160)
                if(line.isBlank() || line.trimStart().startsWith('#')) continue
                val key=line.substringBefore(':').trim()
                val value=line.substringAfter(':',"").trim()
                if(key=="Data_RAW") {
                    val count=fields["Bit_RAW"]?.toIntOrNull() ?: error("缺少 Bit_RAW")
                    require(count in 1..4096 && bits.length+count<=4096)
                    val bytes=value.split(space)
                    require(bytes.size==(count+7)/8)
                    val binary=bytes.joinToString("") {
                        require(it.length==2 && it.toInt(16) in 0..255)
                        it.toInt(16).toString(2).padStart(8,'0')
                    }
                    bits.append(binary.takeLast(count))
                } else if(key=="RAW_Data") {
                    for(part in value.split(space)) {
                        val v=part.toInt()
                        require(times.size<40000 && v!=0 && v!=Int.MIN_VALUE && (v>0)==(times.size%2==0)){"时序应从正值开始、正负交替，最多 40000 项"}
                        times.add(v)
                    }
                } else fields[key]=value
            }
            val protocol=fields["Protocol"] ?: error("缺少协议")
            require(fields["Version"]=="1" && fields["Filetype"] in listOf(
                "Flipper SubGhz RAW File","Flipper SubGhz Key File")){"仅支持 Flipper SubGhz v1"}
            if(protocol=="BinRAW") {
                val te=fields.getValue("TE").toInt()
                require(times.isEmpty() && bits.isNotEmpty() && bits.length==fields.getValue("Bit").toInt())
                require(te>0 && te.toLong()*bits.length<=600000000)
                // RAW begins with a mark, so leading idle intervals are omitted.
                for(bit in bits.toString().trimStart('0')) {
                    val value=if(bit=='1') te else -te
                    if(times.isEmpty() || (times.last()>0)!=(value>0)) times.add(value)
                    else times[times.lastIndex]+=value
                }
            }
            if(protocol=="RAW" || protocol=="BinRAW") require(times.isNotEmpty()){"没有有效脉冲"}
            else require(times.isEmpty())
            val hz=fields["Frequency"]?.toLongOrNull() ?: error("缺少频率")
            require(hz in 1..999999999)
            val preset=fields["Preset"] ?: error("缺少预设")
            val duration=times.sumOf{kotlin.math.abs(it.toLong())}
            require(duration<=600000000){"时序超过 10 分钟"}
            val t=Timings(1.0,1,duration.toInt())
            var start=0
            for(i in times.indices step 2) {
                val low=-times.getOrElse(i+1){0}
                t.edges.add(Pulse(start,times[i],low))
                start+=times[i]+low
            }
            return Sub(hz,preset,t,protocol,fields.filterKeys{it in listOf("Bit","TE","Repeat","Bit_RAW","来源")})
        }
    }
}
