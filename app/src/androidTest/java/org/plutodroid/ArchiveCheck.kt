package org.plutodroid

import android.app.Instrumentation
import android.os.Bundle
import android.provider.DocumentsContract as Docs
import org.json.JSONObject

// Runs in the emulator with a separate, disposable database and no USB access.
class ArchiveCheck:Instrumentation() {
    private lateinit var fixtureName:String
    override fun onCreate(arguments:Bundle?) {
        fixtureName=checkNotNull(arguments?.getString("fixture"))
        start()
    }
    override fun onStart() {
        val result=Bundle()
        try {
            if(fixtureName.startsWith("dtmb-")) {
                verifyTv()
                result.putString("stream","PASS DTMB IQ, profile, MPEG-TS and services")
                finish(-1,result)
                return
            }
            if(fixtureName.startsWith("dvb-")) {
                verifyDvb()
                result.putString("stream","PASS DVB-S and DVB-S2, 12-bit IQ to MPEG TS")
                finish(-1,result)
                return
            }
            verify()
            result.putString("stream","PASS archive, IIOD loopback, retune and trigger, lab window, IQ slice, packet loopback, replay, trigger, continuous, quota, restart, RF profiles and clipping")
            finish(-1,result)
        } catch(t:Throwable) {
            result.putString("stream",t.stackTraceToString())
            finish(0,result)
        }
    }
    private fun verifyTv() {
        val ctx=targetContext
        val tree=checkNotNull(Archive(ctx).use{it.location})
        fun get(ext:String):ByteArray {
            val file=Docs.buildDocumentUriUsingTree(tree,Docs.getTreeDocumentId(tree)+"/"+fixtureName+ext)
            return checkNotNull(ctx.contentResolver.openInputStream(file)).use{it.readBytes()}
        }
        val ts=get(".ts")
        check(probeTv(ctx,List(32){ByteArray(131072)},420){false}==null)
        // Cancelling a live pipe interrupts the diagnostic reader on Android.
        val stop=java.util.concurrent.atomic.AtomicBoolean()
        TvPipeline(ctx,DtmbMode(595,10),false,stop::get){_,_->}.use { pipe ->
            check(pipe.feed(ByteArray(131072)))
            stop.set(true)
            Thread.sleep(250)
        }
        for((ext,expected) in listOf(".iq" to DtmbMode(595,10),".ofdm" to DtmbMode(420,22))) {
            val input=get(ext)
            val chunks=(input.indices step 131072).map{input.copyOfRange(it,minOf(it+131072,input.size))}
            val mode=probeTv(ctx,chunks.take(32),420){false}
            check(mode==expected){"detected $mode"}
            val out=java.io.ByteArrayOutputStream()
            TvPipeline(ctx,checkNotNull(mode),false,{false}){b,n->out.write(b,0,n)}.use { pipe ->
                for(chunk in chunks) if(!pipe.feed(chunk)) break
            }
            val data=out.toByteArray()
            check(data.size>=188*100 && data.size%188==0){"TS size ${data.size}"}
            check(data.contentEquals(ts.copyOf(data.size))){"DTMB payload mismatch, ${data.size} bytes"}
            val guide=TvGuide()
            for(i in data.indices step 188) guide.feed(data,i)
            check(guide.programs.map{it.id}==listOf(41,42) && guide.named){guide.programs.toString()}
        }
    }
    private fun verifyDvb() {
        val ctx=targetContext
        val shared=checkNotNull(Archive(ctx).use{it.location})
        for(s2 in listOf(false,true)) {
            val file=Docs.buildDocumentUriUsingTree(shared,Docs.getTreeDocumentId(shared)+"/"+fixtureName+"-"+s2)
            val out=java.io.ByteArrayOutputStream()
            val config=DvbConfig(2000000,s2,"1/2",false)
            val stream=DvbStream(ctx.applicationInfo.nativeLibraryDir+"/libleandvb.so",config,4000000,out)
            stream.use {
                checkNotNull(ctx.contentResolver.openInputStream(file)).use { src ->
                    val data=src.readBytes()
                    require(data.size%4==0)
                    for(j in 1 until data.size step 2) data[j]=(data[j].toInt() and 15).toByte()
                    for(j in data.indices step 131072) it.feed(data.copyOfRange(j,minOf(j+131072,data.size)))
                }
            }
            check(stream.packets>200 && out.size().toLong()==stream.packets*188L){"TS packet count ${stream.packets}"}
        }
    }
    private fun verify() {
        val ctx=targetContext
        val name="test-archive-"+java.util.UUID.randomUUID()
        try {
            val rf=RfState(ctx,name)
            val profiles=RfTool.entries.associateWith { tool ->
                tool.defaults().copy(rx=30.0+tool.ordinal,tx=-55.0-tool.ordinal*0.25)
            }
            profiles.forEach { (tool,p)->rf.save(tool,p) }
            val restored=RfState(ctx,name)
            profiles.forEach { (tool,p)->check(restored[tool]==p) }
            val meter=ClipMeter()
            meter.feed(byteArrayOf(-1,7,0,8,0,-8,-1,15))
            check(meter.take()==RfMeter(2048,3,4))
            meter.feed(byteArrayOf(0,0,0,7))
            check(meter.take().label.isEmpty())
            meter.feed(byteArrayOf(0,0,-1,7))
            check(meter.take().label.contains("削顶"))
        } finally {ctx.deleteSharedPreferences(name)}
        val rate=500000
        val setup=Setup(433920000,rate,null,null,"test")
        val shared=checkNotNull(Archive(ctx).use { it.location }) { "Select Documents/PlutoDroid in the app first" }
        val file=Docs.buildDocumentUriUsingTree(shared,Docs.getTreeDocumentId(shared)+"/"+fixtureName)
        val fixture=checkNotNull(ctx.contentResolver.openInputStream(file)).use { it.readBytes() }
        val silence=ByteArray(131072)
        val values=ByteArray(4096*4) { i -> if(i%2==0) (i/4).toByte() else (i/4 shr 8).toByte() }
        check(Iq12.unpack(Iq12.pack(values),4096*3).contentEquals(values))
        check(Iq12.pack(Iq12.unpack(Iq12.pack(fixture),fixture.size/4*3)).contentEquals(Iq12.pack(fixture)))
        var testDir:android.net.Uri?=null
        try {
            Archive(ctx,name).use { db ->
                db.prepare()
                val tree=checkNotNull(db.location)
                val docs=android.provider.DocumentsContract.getTreeDocumentId(tree)
                testDir=android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,"$docs/$name")
                db.configure(Recording.SMART,50000000)
                var warn=""
                fun record(m:Recording)=Capture(db,setup,rate,m){warn=it}
                record(Recording.LOG).use {
                    it.push(silence,Readback("manual",31.0))
                    it.push(silence,Readback("fast_attack",65.0))
                    it.decoded("{}",0.0)
                    it.decoded("{}",0.08)
                }
                val settings=db.list(false,false,0).items.map { it.setup }
                check(settings[0].rxMode=="fast_attack" && settings[0].rxDb==65.0 && settings[1].gain==31)
                check(db.list(true,false,0).total==0L)
                record(Recording.SMART).use { cap ->
                    val filter=Decimator(rate,rate)
                    Decoder(ctx,"cs16",setup.hz,null,rate) { line ->
                        val time=JSONObject(line).getString("time").removePrefix("@").removeSuffix("s").toDouble()
                        cap.decoded(line,time)
                    }.use { d ->
                        fun send(b:ByteArray) {
                            cap.push(b)
                            d.input.write(filter.convert(b))
                        }
                        repeat(52){ send(silence) }
                        for(i in fixture.indices step silence.size) send(fixture.copyOfRange(i,i+silence.size))
                        repeat(10){ send(silence) }
                    }
                }
                check(warn==""){warn}
                val rows=db.list(false,false,0).items.filter { JSONObject(it.json!!).optInt("id")==5069 }
                check(rows.isNotEmpty()){db.list(false,false,0).toString()}
                val event=rows.first()
                val first=checkNotNull(event.json)
                check(JSONObject(first).has("rssi"))
                val exported=java.io.StringWriter()
                db.export(exported)
                check(exported.toString().lines().contains(first))
                check(event.bytes>0 && rows.all { it.clip==event.clip })
                // Verify a non-aligned window across the 32768-sample block boundary.
                val prefix=java.io.ByteArrayOutputStream()
                db.read(event.clip) { prefix.write(it); prefix.size()<65536*4 }
                val window=java.io.ByteArrayOutputStream()
                val lab=Lab(33001,event.input)
                db.read(event.clip,31999,33001) {
                    window.write(it)
                    lab.feed(it)
                    true
                }
                lab.finish()
                check(window.toByteArray().contentEquals(prefix.toByteArray().copyOfRange(31999*4,65000*4)))
                check(runCatching { db.read(event.clip,event.bytes/3,1){true} }.isFailure)
                val slice=Transmission(event.setup.hz,-60.0,event,1,count=16001)
                slice.withInput(db) { input ->
                    val expected=ByteArray(64004)
                    db.read(event.clip) { raw ->
                        for(i in expected.indices step 2) {
                            val v=((raw[i+4].toInt() and 255) or (raw[i+5].toInt() shl 8)) shl 4
                            expected[i]=v.toByte()
                            expected[i+1]=(v shr 8).toByte()
                        }
                        false
                    }
                    check(input.next()!!.contentEquals(expected.copyOf(64000)))
                    val tail=input.next()!!
                    check(tail.copyOf(4).contentEquals(expected.copyOfRange(64000,64004)))
                    check(tail.drop(4).all { it==0.toByte() } && input.next()==null)
                }
                val sensor=Packet(packetBits(temperatureHex(66,235),true),Encoding.PPM,500,2000,4000,0,6000,10)
                var sensorOk=false
                Decoder(ctx,"cs16",setup.hz,null,rate) {
                    val json=JSONObject(it)
                    if(json.optString("model")=="Generic-Temperature" && json.optInt("id")==66 &&
                        json.optDouble("temperature_C")==23.5) sensorOk=true
                }.use { d ->
                    Transmission(setup.hz,-60.0,packet=sensor).withInput(db) { input ->
                        while(true) d.input.write(input.next() ?: break)
                    }
                }
                check(sensorOk) { "Sensor loopback failed" }
                db.edit(event.id,true,"protected")
                val filter=Decimator(rate,rate)
                var match=false
                Decoder(ctx,"cs16",setup.hz,null,rate) {
                    val json=JSONObject(it)
                    if(json.optInt("id")==5069 && json.optInt("cmd")==192) match=true
                }.use { d -> db.read(event.clip){ d.input.write(filter.convert(it));true } }
                check(match){"IQ replay failed"}
                record(Recording.SIGNAL).use { cap ->
                    repeat(8){cap.push(silence)}
                    cap.push(fixture.copyOfRange(0,silence.size).also { it.fill(0,0,4096); it[5000]=127 })
                    repeat(8){cap.push(silence)}
                }
                check(db.list(true,false,0).total==2L)
                record(Recording.ALL).use { cap ->
                    repeat(160){cap.push(silence)}
                    cap.decoded("{}",10.1)
                }
                val h=db.list(true,false,0)
                check(h.total==4L && h.items.take(2).sumOf{it.bytes}==160L*32768*3)
                // An independent RAW recording must drain its queue and stop before evicting history.
                val rawSetup=Setup(2402000000L,rate,null,null,"RAW check")
                db.configure(Recording.SMART,h.used+silence.size/4*3)
                val raw=RawWriter(db,rawSetup,rate,false)
                raw.use { writer ->
                    writer.offer(silence)
                    writer.offer(silence)
                }
                check(raw.samples==32768L && raw.failure.contains("配额"))
                val after=db.list(true,false,0)
                check(after.total==5L && after.items.first().setup==rawSetup)
                check(after.used==db.quota)
                db.configure(Recording.SIGNAL,event.bytes)
                db.makeRoom(0)
                check(db.list(true,false,0).items.single().id==event.clip)
                record(Recording.ALL).use { it.push(silence) }
                check(warn.contains("配额"))
            }
            Archive(ctx,name).use { db ->
                val all=db.list(false,false,0)
                check(all.items.first().bytes==0L && all.items.first().clip!=0L)
                val saved=db.list(false,true,0).items.single()
                check(db.mode==Recording.SIGNAL && db.quota==saved.bytes)
                check(saved.note=="protected" && saved.bytes>0L)
                db.configure(Recording.SMART,50000000)
                checkReceiver(ctx.applicationContext as android.app.Application,db,fixture)
            }
        } finally {
            testDir?.let { android.provider.DocumentsContract.deleteDocument(ctx.contentResolver,it) }
        }
    }
}
