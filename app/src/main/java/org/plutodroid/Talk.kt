package org.plutodroid

// TX requires a separate, explicit arming step on the live NFM screen.
// Hardware capability does not establish a user's operating privileges.
fun voiceChannel(hz: Long) = hz in 144500000L..145790000L || hz in 430100000L..439900000L

interface TxPort {
    fun attr(node: Node, path: String): String
    fun setAttr(node: Node, path: String, value: String)
    fun command(line: String): Int
    fun sendIq(data: ByteArray)
}

// One 32 ms block = 512 samples at 16 kHz = 16000 complex samples at 500 kS/s.
// No cyclic buffers. Keep TX attenuated until the first microphone block is available.
fun TxPort.talk(phy: Node, dac: Node, hz: Long, gainDb:Double, held: () -> Boolean, onAir: () -> Unit, capture: () -> ByteArray) {
    require(voiceChannel(hz))
    streamTx(phy,dac,hz,500000,gainDb,held,onAir,capture)
}

fun TxPort.sendPacket(phy:Node,dac:Node,hz:Long,sps:Int,gainDb:Double,active:()->Boolean,
                      onAir:()->Unit,input:PacketInput) {
    require(packetChannel(hz)) { "频率不在数据发送测试范围内" }
    require(sps in listOf(500000,1000000,2000000,2500000,3000000,4000000))
    streamTx(phy,dac,hz,sps,gainDb,active,onAir,input::next)
}

private fun TxPort.streamTx(phy:Node,dac:Node,hz:Long,sps:Int,gainDb:Double,held:()->Boolean,
                            onAir:()->Unit,capture:()->ByteArray?) {
    check((0..1).all { dac.formats[it]=="le:S16/16>>0" }) { "不支持的 TX 采样格式" }
    val power = "OUTPUT altvoltage1 powerdown"
    val lo = "OUTPUT altvoltage1 frequency"
    val rate = "OUTPUT voltage0 sampling_frequency"
    val bw = "OUTPUT voltage0 rf_bandwidth"
    val gain=TX_GAIN
    val limits=gainRange(phy,gain)
    require(gainDb<=0 && limits.accepts(gainDb)) { "发射增益不符合当前设备范围或步进" }
    val mute=dbText(limits.min)
    val second = "OUTPUT voltage1 hardwaregain"
    val attrs = mutableListOf(power,lo,rate,bw,gain)
    if (second in phy.attrs) attrs.add(second)
    val old = attrs.associateWith { attr(phy,it).substringBefore(' ') }
    val oldDac = attr(dac,rate)
    check(old.getValue(power) in listOf("0","1"))
    check("${rate}_available" in dac.attrs && oldDac.toLong() > 0)
    for (path in dac.attrs.filter { it.endsWith(" scale") && it.startsWith("OUTPUT altvoltage") }) {
        check(attr(dac,path).toDouble() == 0.0) { "请先关闭硬件 DDS 信号源" }
    }
    if (!held()) return
    fun put(key: String,value: String) {
        setAttr(phy,key,value)
        val actual = attr(phy,key).substringBefore(' ').toDouble()
        check(kotlin.math.abs(actual-value.toDouble()) <= if(key==lo) 100.0 else 0.001) {
            "TX 参数读回不一致 · $key"
        }
    }
    var opened = false
    try {
        put(power,"1")
        put(gain,mute)
        if (second in old) put(second,mute)
        put(rate,(if(sps<=2000000) sps*8 else sps).toString())
        put(bw,maxOf(1000000,sps).toString())
        put(lo,hz.toString())
        check(gainRange(phy,gain).accepts(gainDb)) { "此频点不支持所选发射增益" }
        check(sps.toString() in attr(dac,"${rate}_available").split(' ')) { "固件不支持 $sps S/s 发射" }
        setAttr(dac,rate,sps.toString())
        check(attr(dac,rate)==sps.toString())
        if (!held()) return
        command("OPEN ${dac.id} 16000 00000003")
        opened=true
        var keyed=false
        var reported=false
        while (held()) {
            val data=capture()
            if(data==null) {
                // Drain queued samples with silence before powering down the non-cyclic output.
                if(keyed && held()) {
                    command("WRITEBUF ${dac.id} 64000")
                    sendIq(ByteArray(64000))
                    if(held()) Thread.sleep(1+16000000L/sps)
                }
                break
            }
            require(data.size==64000)
            if (!held()) break
            if (!keyed) {
                put(power,"0")
                if (!held()) break
                put(gain,dbText(gainDb))
                keyed=true
            }
            if (!held()) break
            command("WRITEBUF ${dac.id} ${data.size}")
            // Complete the agreed IIOD frame even if released during the handshake.
            val live=held()
            if (!live) data.fill(0)
            sendIq(data)
            if (!live) break
            if (!reported && held()) {
                reported=true
                onAir()
            }
        }
    } finally {
        val failures=mutableListOf<String>()
        fun attempt(name: String, action: () -> Unit) {
            try { action() } catch (_:Exception) { failures.add(name) }
        }
        attempt("静音"){ put(gain,mute) }
        attempt("关闭本振"){ put(power,"1") }
        if (opened) attempt("关闭 TX 缓冲"){ command("CLOSE ${dac.id}") }
        for (key in listOf(lo,rate,bw)) attempt(key) { put(key,old.getValue(key)) }
        attempt("DAC 采样率"){
            if (attr(dac,rate)!=oldDac) setAttr(dac,rate,oldDac)
            check(attr(dac,rate)==oldDac)
        }
        if (failures.isEmpty()) {
            attempt(gain){ put(gain,old.getValue(gain)) }
            if (second in old) attempt(second){ put(second,old.getValue(second)) }
            if (failures.isEmpty()) attempt(power){ put(power,old.getValue(power)) }
        }
        check(failures.isEmpty()) { "未能确认 TX 已恢复，请断开 Pluto 电源检查 · ${failures.joinToString()}" }
    }
}
