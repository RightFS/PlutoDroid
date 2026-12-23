package org.plutodroid

import kotlin.math.*

const val RX_GAIN="INPUT voltage0 hardwaregain"
const val RX_MODE="INPUT voltage0 gain_control_mode"
const val TX_GAIN="OUTPUT voltage0 hardwaregain"
val gainModes=linkedMapOf("slow_attack" to "慢速自动","fast_attack" to "快速自动","hybrid" to "混合自动","manual" to "手动")
fun dbText(value:Double)=value.toBigDecimal().stripTrailingZeros().toPlainString()

data class GainRange(val min:Double,val step:Double,val max:Double) {
    init {
        require(min.isFinite() && max.isFinite() && step.isFinite() && step>0 && min<=max)
    }
    fun snap(v:Double)=(min+round((v.coerceIn(min,max)-min)/step)*step).coerceIn(min,max)
    fun accepts(v:Double)=v.isFinite() && abs(snap(v)-v)<0.00001
    companion object {
        fun parse(value:String):GainRange {
            val p=value.substringAfter('[').substringBefore(']').trim().split(Regex("\\s+")).map {it.toDouble()}
            require(p.size==3) { "无法识别硬件增益范围" }
            return GainRange(p[0],p[1],p[2])
        }
    }
}

enum class RfTool(val title:String,val tx:Boolean=false) {
    RTL("rtl_433"), SWEEP("通用扫频"), RAW("RAW 录制"), RADIO("收音机"), TALK("对讲",true),
    DATA("信号发送",true), TEST("硬件测试"), MONITOR("多频监听"), SAT("卫星接收"), TV("地面电视");
    fun defaults()=RfProfile(if(this==TEST)"keep" else "slow_attack",40.0,if(this==TALK)-30.0 else -60.0)
}
data class RfProfile(val mode:String,val rx:Double,val tx:Double)
data class RfCaps(val rx:GainRange=GainRange(-1.0,1.0,73.0),val tx:GainRange=GainRange(-89.75,0.25,0.0),
                  val modes:List<String> = gainModes.keys.toList(),val hz:Long=0)
data class Readback(val mode:String,val gain:Double,val limited:Boolean=false)
data class RfMeter(val peak:Int=0,val clipped:Long=0,val total:Long=0) {
    val label get()=when {
        clipped>0 -> "削顶 $clipped/$total · 请降低增益"
        peak>=1843 -> "接近满量程"
        else -> ""
    }
}

// Count rail hits on signed 12-bit I and Q, including zero-extended USB containers.
class ClipMeter {
    private var peak=0
    private var clipped=0L
    private var total=0L
    fun feed(raw:ByteArray) {
        val result=Modem.measureRails(raw)
        peak=max(peak,result.toInt())
        total+=raw.size/2
        clipped+=result ushr 32
    }
    fun take()=RfMeter(peak,clipped,total).also {peak=0;clipped=0;total=0}
}

fun TxPort.readGain(phy:Node,path:String)=attr(phy,path).substringBefore(' ').toDouble()
fun TxPort.gainRange(phy:Node,path:String)=GainRange.parse(attr(phy,"${path}_available"))
fun TxPort.applyRx(phy:Node,profile:RfProfile,caps:RfCaps):Readback {
    if(profile.mode=="keep") return Readback(attr(phy,RX_MODE),readGain(phy,RX_GAIN))
    require(profile.mode in caps.modes) { "固件不支持 ${profile.mode}" }
    if(attr(phy,RX_MODE)!=profile.mode) setAttr(phy,RX_MODE,profile.mode)
    val mode=attr(phy,RX_MODE)
    check(mode==profile.mode) { "RX 增益模式读回不一致" }
    val target=caps.rx.snap(profile.rx)
    if(mode=="manual") setAttr(phy,RX_GAIN,dbText(target))
    val actual=readGain(phy,RX_GAIN)
    check(mode!="manual" || abs(actual-target)<0.001) { "RX 增益读回不一致 · $actual dB" }
    return Readback(mode,actual,mode=="manual" && !caps.rx.accepts(profile.rx))
}
