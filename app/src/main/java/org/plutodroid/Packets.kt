package org.plutodroid

import java.io.DataInputStream
import kotlin.math.*

// Subsets for short, supervised bench tests. This is not an allocation or license check.
fun packetChannel(hz:Long)=hz in 314000000L..316000000L || hz in 433050000L..434790000L ||
    hz in 863000000L..870000000L || hz in 902000000L..928000000L || hz in 2400000000L..2483500000L

enum class Encoding(val label:String) { PPM("OOK PPM"),PWM("OOK PWM"),NRZ("OOK NRZ"),FSK("2-FSK") }

fun packetBits(text:String,hex:Boolean):String {
    val clean=text.filterNot { it.isWhitespace() }
    require(clean.isNotEmpty() && clean.length<=if(hex) 512 else 2048) { "数据长度须为 1–2048 位" }
    if(!hex) {
        require(clean.all { it=='0' || it=='1' }) { "二进制仅支持 0 和 1" }
        return clean
    }
    return buildString {
        clean.forEach { digit ->
            val n=digit.digitToIntOrNull(16) ?: error("请输入十六进制数字，不带 0x")
            append(n.toString(2).padStart(4,'0'))
        }
    }
}

// Matches the 24-bit Generic-Temperature decoder. Battery field fixed at 1.
fun temperatureHex(id:Int,tenths:Int):String {
    require(id in 0..255 && tenths in -2048..2047)
    val value=0x4000 or ((tenths and 0xfff) shl 2)
    return "%02X %02X %02X".format(java.util.Locale.US,id,value shr 8,value and 255)
}

// Pulse lengths are expressed in microseconds. Round absolute boundaries to avoid timing drift.
data class Packet(val bits:String,val coding:Encoding,val width:Int,val zero:Int,val one:Int,
                  val deviation:Int,val gap:Int,val copies:Int) {
    val rate=500000
    private val pulse=coding==Encoding.PPM || coding==Encoding.PWM
    val samples:Int
    init {
        require(bits.length in 1..2048 && bits.all { it=='0'||it=='1' }) { "无效位流" }
        require(width in 4..100000 && gap in 0..1000000 && copies in 1..32) { "请检查时长和帧数" }
        if(pulse) require(zero in 4..100000 && one in 4..100000 && zero!=one) { "0 和 1 的时长须不同，范围 4–100000 μs" }
        if(coding==Encoding.FSK) require(deviation in 1..180000) { "频偏范围 1–180000 Hz" }
        val frame=bits.sumOf { width.toLong()+if(!pulse) 0 else if(it=='0') zero else one }+
            (if(coding==Encoding.PPM) width else 0)+gap
        val duration=frame*copies+40000
        require(duration<=10000000L) { "总时长超过 10 秒，请减少帧数或时长" }
        samples=((duration+1)/2).toInt()
    }
    fun synthesize():ByteArray {
        val iq=ByteArray(samples*4)
        var us=0
        var pos=0
        var phase=0.0
        fun segment(length:Int,carrier:Boolean,shift:Int=0) {
            us+=length
            val end=(us+1)/2
            if(!carrier) { pos=end; return }
            val delta=2*PI*shift/rate
            while(pos<end) {
                val i=if(shift==0) 16384 else (16384*cos(phase)).roundToInt()
                val q=if(shift==0) 0 else (16384*sin(phase)).roundToInt()
                val p=pos++*4
                iq[p]=i.toByte()
                iq[p+1]=(i shr 8).toByte()
                iq[p+2]=q.toByte()
                iq[p+3]=(q shr 8).toByte()
                phase+=delta
            }
        }
        segment(10000,false)
        repeat(copies) {
            for(bit in bits) {
                val t=if(bit=='1') one else zero
                when(coding) {
                    Encoding.PPM -> {segment(width,true); segment(t,false)}
                    Encoding.PWM -> {segment(t,true); segment(width,false)}
                    Encoding.NRZ -> segment(width,bit=='1')
                    Encoding.FSK -> segment(width,true,if(bit=='1') deviation else -deviation)
                }
            }
            if(coding==Encoding.PPM) segment(width,true)
            segment(gap,false)
        }
        segment(30000,false)
        check(pos==samples)
        return iq
    }
}

// IQ12 stores the low twelve bits of each signed component. The DAC expects left-aligned CS16.
fun iq12ToDac(packed:ByteArray,n:Int,out:ByteArray) {
    require(n%3==0 && n<=packed.size && out.size>=n/3*4)
    var j=0
    for(i in 0 until n step 3) {
        val b=packed[i+1].toInt()
        out[j++]=(packed[i].toInt() shl 4).toByte()
        out[j++]=(((packed[i].toInt() and 255) shr 4) or (b shl 4)).toByte()
        out[j++]=(b and 240).toByte()
        out[j++]=packed[i+2]
    }
}

class PacketInput(private val stream:DataInputStream,private val packed:Boolean,private var remaining:Long) {
    private val raw=ByteArray(48000)
    private val block=ByteArray(64000)
    var delivered=0L
        private set
    fun next():ByteArray? {
        if(remaining==0L) return null
        val count=minOf(remaining,16000L).toInt()
        if(count<16000) block.fill(0)
        if(packed) {
            stream.readFully(raw,0,count*3)
            iq12ToDac(raw,count*3,block)
        } else stream.readFully(block,0,count*4)
        remaining-=count
        delivered+=count
        return block
    }
}

data class Transmission(val hz:Long,val gain:Double,val entry:Entry?=null,val start:Long=0,
                        val packet:Packet?=null,val count:Long=packet?.samples?.toLong() ?: 0L) {
    val rate=entry?.input ?: 500000
    init {
        require((entry==null)!=(packet==null))
        require(hz in 1L..6000000000L && gain.isFinite() && gain<=0)
        require(count in 1L..rate*10L) { "单次发送时长须大于 0 且不超过 10 秒" }
        if(entry!=null) {
            require(entry.setup.hz==hz && start>=0 && start<=entry.bytes/3-count) { "截取超出 IQ 文件" }
        } else require(count==packet!!.samples.toLong())
    }
    fun withInput(archive:Archive,action:(PacketInput)->Unit) {
        if(entry!=null) archive.withSlice(entry,start,count,action)
        else DataInputStream(packet!!.synthesize().inputStream()).use { action(PacketInput(it,false,count)) }
    }
}
