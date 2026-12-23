package org.plutodroid

import java.net.*
import java.io.*
import kotlin.concurrent.thread

// Real TCP socket, fragmented replies, no connection to any physical radio.
fun checkReceiver(app:android.app.Application,db:Archive,fixture:ByteArray) {
    val radio=Radio(app)
    val initial="440000000"
    val lo="phy OUTPUT altvoltage0 frequency"
    val attrs=mutableMapOf(
        lo to initial,"${lo}_available" to "[70000000 1 6000000000]",
        "phy INPUT voltage0 sampling_frequency" to "4000000",
        "rx INPUT voltage0 sampling_frequency" to "500000",
        "rx INPUT voltage0 sampling_frequency_available" to "500000 4000000",
        "phy INPUT voltage0 rf_bandwidth" to "1000000",
        "phy $RX_MODE" to "slow_attack","phy ${RX_MODE}_available" to "slow_attack manual",
        "phy $RX_GAIN" to "30","phy ${RX_GAIN}_available" to "[0 1 70]",
        "phy $TX_GAIN" to "-30","phy ${TX_GAIN}_available" to "[-89.75 0.25 0]"
    )
    val xml="""<context description="loopback"><device id="phy" name="ad9361-phy"/>
        <device id="rx" name="cf-ad9361-lpc"><channel id="voltage0" type="input">
        <attribute name="sampling_frequency_available"/><scan-element index="0" format="le:S12/16&gt;&gt;0"/>
        <scan-element index="1" format="le:S12/16&gt;&gt;0"/></channel></device></context>"""
    val tuned=mutableListOf<String>()
    val server=ServerSocket(0,1,InetAddress.getByName("127.0.0.1"))
    var failure:Throwable?=null
    val worker=thread {
        try {
            server.use { it.accept().use { socket ->
                socket.soTimeout=5000
                val input=socket.getInputStream().bufferedReader()
                val out=socket.getOutputStream()
                fun send(s:String)=out.write("$s\n".toByteArray())
                fun text(s:String){send(s.length.toString());send(s)}
                var blocks=0
                while(true) {
                    val cmd=input.readLine() ?: break
                    when(cmd.substringBefore(' ')) {
                        "PRINT" -> text(xml)
                        "READ" -> text(attrs.getValue(cmd.substringAfter(' ')))
                        "WRITE" -> {
                            val n=cmd.substringAfterLast(' ').toInt()
                            attrs[cmd.substringAfter(' ').substringBeforeLast(' ')]=buildString{repeat(n){append(input.read().toChar())}}
                            send(n.toString())
                        }
                        "OPEN" -> {tuned.add(attrs.getValue(lo));send("0")}
                        "CLOSE" -> send("0")
                        "READBUF" -> {
                            val data=ByteArray(131072)
                            if(++blocks==2) for(i in 0..4095 step 4) data[i+1]=4
                            send("131072")
                            send("00000003")
                            out.write(data,0,901)
                            out.write(data,901,data.size-901)
                        }
                        else -> error(cmd)
                    }
                }
            }}
        } catch(t:Throwable) { failure=t }
    }
    var count=0
    NetworkIio("127.0.0.1",server.localPort).use { bus ->
        val iio=Iio(bus,radio.rf,RfTool.MONITOR)
        val cfg=WatchConfig(listOf(315000000L,433920000L),120,100,50,-30,true)
        radio.extras.runWatch(cfg,iio,db){++count==5}
    }
    worker.join()
    failure?.let{throw it}
    check(attrs[lo]==initial && tuned==listOf("315000000","433920000")){tuned.toString()}
    val clip=db.list(true,false,0).items.first()
    check(clip.setup.hz==315000000L && clip.bytes==3L*32768*3){clip.toString()}
    check(radio.extras.readings.getValue(315000000L).hits==1)
    val setup=Setup(433920000,500000,null,null,"decode-test")
    val cfg=WatchConfig(listOf(setup.hz),100,0,100,-40,false,mode=2,model="Generic-Remote")
    fun classify(mode:Int):String {
        val test=WatchClip(radio,db,setup,500000,cfg.copy(mode=mode))
        test.offer(fixture)
        test.offer(ByteArray(131072))
        return test.finish()
    }
    val before=db.list(true,false,0).total
    check(classify(3).contains("跳过"))
    check(db.list(true,false,0).total==before)
    check(classify(2).contains("Generic-Remote"))
    check(db.list(true,false,0).total==before+1)
    check(db.list(false,false,0).items.first().clip==db.list(true,false,0).items.first().clip)
    radio.archive.close()
}
