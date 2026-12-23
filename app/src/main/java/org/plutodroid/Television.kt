package org.plutodroid

import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock.elapsedRealtime
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import androidx.compose.runtime.*
import org.json.JSONArray
import java.io.*
import java.util.concurrent.atomic.AtomicLong

val tvRegions=linkedMapOf(
    "深圳" to listOf(474,506,554,562,666,674),
    "香港" to listOf(482,522,538,586,602),
    "深港" to listOf(474,482,506,522,538,554,562,586,602,666,674),
    "UHF" to (474..698 step 8).toList()
)

data class StationTv(val hz:Long,val mode:DtmbMode?,val program:TvProgram,val file:Uri?=null)
class VideoSession(val read:ParcelFileDescriptor,val station:StationTv) {
    @Volatile var ended=false
}
private class ProgramReader {
    private val guide=TvGuide()
    private val packet=ByteArray(188)
    private var count=0
    @Volatile var items=listOf<TvProgram>()
    @Volatile var named=false
    fun consume(buf:ByteArray,n:Int) {
        var off=0
        while(off<n) {
            val take=minOf(n-off,188-count)
            buf.copyInto(packet,count,off,off+take)
            off+=take
            count+=take
            if(count==188) {
                check(packet[0]==0x47.toByte()){"需要 188 字节 MPEG-TS 数据流"}
                guide.feed(packet)
                count=0
            }
        }
        items=guide.programs
        named=guide.named
    }
}

class Television(private val r:Radio) {
    private val prefs=r.app.getSharedPreferences("dtmb",0)
    var stations by mutableStateOf(load())
        private set
    var local by mutableStateOf(emptyList<StationTv>())
    var session by mutableStateOf<VideoSession?>(null)
        private set
    var progress by mutableFloatStateOf(0f)
    val report=mutableStateMapOf<Long,String>()
    var scanning by mutableStateOf(false)

    private fun load()=runCatching {
        val list=JSONArray(prefs.getString("services","[]"))
        List(list.length()){i->
            val a=list.getJSONArray(i)
            StationTv(a.getLong(0),DtmbMode(a.getInt(1),a.getInt(2)),
                TvProgram(a.getInt(3),a.getString(4),a.getString(5),a.getBoolean(6)))
        }
    }.getOrDefault(emptyList())

    fun save(items:List<StationTv>) {
        stations=items.sortedWith(compareBy({it.hz},{it.program.id}))
        val list=JSONArray()
        for(s in stations) {
            val m=checkNotNull(s.mode)
            val p=s.program
            list.put(JSONArray().put(s.hz).put(m.pn).put(m.index).put(p.id).put(p.name).put(p.codec).put(p.pay))
        }
        prefs.edit().putString("services",list.toString()).apply()
    }

    fun scan(channels:List<Long>,forced:DtmbMode?=null)=r.runTask {
        scanning=true
        progress=0f
        report.clear()
        try {
            r.hardware { iio ->
                val range=iio.rxLimits()
                var found=0
                for((i,hz) in channels.withIndex()) {
                    if(r.stop) break
                    val label="${i+1}/${channels.size} · ${dialText(hz)} MHz"
                    r.status="搜索 $label"
                    r.metrics="已找到 $found 个电视节目"
                    if(hz !in range) {report[hz]="超出调谐范围";continue}
                    val mode=forced ?: acquire(iio,hz)
                    if(r.stop) break
                    if(mode==null) report[hz]="未锁定 DTMB"
                    else {
                        r.status="读取节目表 $label"
                        r.metrics=mode.label
                        val services=discover(iio,hz,mode)
                        if(r.stop) break
                        if(services.isNotEmpty()) {
                            save(stations.filterNot{it.hz==hz}+services.map{StationTv(hz,mode,it)})
                            found+=services.size
                        }
                        report[hz]=mode.label+if(services.isEmpty())" · 未找到节目" else " · ${services.size} 台"
                    }
                    progress=(i+1f)/channels.size
                }
                r.status="搜索结束 · 本次找到 $found 个电视节目"
                r.metrics="未收到节目的频点保留上次结果"
            }
        } finally {scanning=false}
    }

    private fun acquire(iio:Iio,hz:Long):DtmbMode? {
        val blocks=ArrayList<ByteArray>()
        var skip=2
        iio.raw(hz,TV_RATE){data,_,_->
            if(skip--<=0) blocks.add(data)
            !r.stop && blocks.size<32
        }
        val first=when(hz/1000000L){474L,506L,562L,674L->420;else->945}
        return probeTv(r.app,blocks,first){r.stop}
    }

    private fun discover(iio:Iio,hz:Long,mode:DtmbMode):List<TvProgram> {
        val reader=ProgramReader()
        var blocks=0
        var skip=2
        val deadline=elapsedRealtime()+18000
        val pipeline=TvPipeline(r.app,mode,false,{r.stop || elapsedRealtime()>deadline},reader::consume)
        try {
            pipeline.use { d ->
                iio.raw(hz,TV_RATE){data,_,_->
                    if(skip-- > 0) true else {
                        ++blocks
                        !r.stop && elapsedRealtime()<deadline && d.feed(data) &&
                            blocks<900 && !(reader.named && blocks>=460)
                    }
                }
            }
        } catch(e:IOException) {
            if(elapsedRealtime()<deadline) throw e
        } catch(e:IllegalStateException) {
            // A detected header can still have no clean FEC blocks.
            if(!e.message.orEmpty().startsWith("DTMB 解调器")) throw e
        }
        return reader.items
    }

    fun inspectFile(uri:Uri)=r.runTask {
        local=emptyList()
        r.status="解析本地节目表"
        val reader=ProgramReader()
        checkNotNull(r.app.contentResolver.openInputStream(uri)).use { input ->
            val buf=ByteArray(188*256)
            var bytes=0
            while(!r.stop && bytes<16*1024*1024) {
                val n=input.read(buf)
                if(n<0) break
                reader.consume(buf,n)
                bytes+=n
                if(reader.named && bytes>1024*1024) break
            }
        }
        local=reader.items.map{StationTv(0,null,it,uri)}
        r.status="本地 TS · ${local.size} 个电视节目"
    }

    fun play(s:StationTv)=r.runTask {
        val pipe=ParcelFileDescriptor.createPipe()
        val video=VideoSession(pipe[0],s)
        r.status="正在缓冲 · ${s.program.name}"
        session=video
        val poll=StructPollfd().apply{fd=pipe[1].fileDescriptor;events=OsConstants.POLLOUT.toShort()}
        val bytes=AtomicLong()
        fun write(data:ByteArray,n:Int) {
            var i=0
            val limit=elapsedRealtime()+10000
            while(i<n && !r.stop) {
                if(Os.poll(arrayOf(poll),150)==0) {
                    check(elapsedRealtime()<limit){"播放器无响应"}
                    continue
                }
                i+=Os.write(poll.fd,data,i,minOf(n-i,4096))
            }
            if(bytes.getAndAdd(i.toLong())==0L && i>0) r.status=s.program.name+" · "+s.program.codec
        }
        try {
            if(s.file!=null) {
                r.source="本地 MPEG-TS"
                checkNotNull(r.app.contentResolver.openInputStream(s.file)).use { src ->
                    val buf=ByteArray(188*64)
                    while(!r.stop) {
                        val n=src.read(buf)
                        if(n<0) break
                        write(buf,n)
                    }
                }
            } else r.hardware { iio ->
                val mode=checkNotNull(s.mode)
                var blocks=0L
                var start=0L
                var next=0L
                var previous=0L
                var base=0L
                TvPipeline(r.app,mode,false,{r.stop},::write).use { d ->
                    iio.raw(s.hz,TV_RATE){data,_,_->
                        val now=elapsedRealtime()
                        if(start==0L) start=now
                        blocks++
                        if(now>=next) {
                            next=now+700
                            val speed=(blocks-base)*32768.0/(now-previous+1)/1000
                            base=blocks
                            previous=now
                            r.metrics="${dialText(s.hz)} MHz · ${mode.label}"+if(now-start<1500)"" else
                                "\n%.2f MS/s".format(speed)+if(speed<9.5)" · 吞吐偏低，可能卡顿" else ""
                        }
                        if(now-start>18000 && bytes.get()==0L) error("未解出 TS，请重新搜台或检查信号")
                        !r.stop && (blocks<=2 || d.feed(data))
                    }
                }
            }
            pipe[1].close()
            val until=elapsedRealtime()+60000
            while(!r.stop && !video.ended && elapsedRealtime()<until) Thread.sleep(100)
            r.status="播放结束"
        } catch(e:Exception) {
            if(!r.stop) throw e
        } finally {
            pipe[1].close()
            session=null
            pipe[0].close()
        }
    }
}
