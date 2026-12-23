package org.plutodroid

import java.io.*
import java.util.ArrayDeque
import kotlin.math.*

// Low 12 bits of each Pluto container are meaningful. Three bytes = I0..7, I8..11 | Q0..3, Q4..11.
object Iq12 {
    fun pack(raw:ByteArray):ByteArray {
        require(raw.size%4==0)
        val dst=ByteArray(raw.size/4*3)
        var j=0
        for(i in raw.indices step 4) {
            val q=raw[i+2].toInt() and 255
            dst[j++]=raw[i]
            dst[j++]=((raw[i+1].toInt() and 15) or (q shl 4)).toByte()
            dst[j++]=((q ushr 4) or (raw[i+3].toInt() shl 4)).toByte()
        }
        return dst
    }
    fun unpack(packed:ByteArray,n:Int):ByteArray {
        require(n%3==0)
        val dst=ByteArray(n/3*4)
        var j=0
        for(i in 0 until n step 3) {
            val b=packed[i+1].toInt() and 255
            dst[j++]=packed[i]
            dst[j++]=(b and 15).toByte()
            dst[j++]=((b ushr 4) or (packed[i+2].toInt() shl 4)).toByte()
            dst[j++]=((packed[i+2].toInt() and 255) ushr 4).toByte()
        }
        return dst
    }
}

// Measure short windows so gaps between OOK pulses don't dilute the trigger.
class Burst(private val margin:Double=10.0) {
    private var floor=0.0
    var level=-120
    fun detect(data:ByteArray):Boolean {
        var peak=0.0
        var low=Double.MAX_VALUE
        for(i in data.indices step 1024) {
            var power=0L
            val end=min(i+1024,data.size)
            for(p in i until end step 2) {
                val x=((data[p].toInt() and 255) or (data[p+1].toInt() shl 8)) shl 20 shr 20
                power+=x*x
            }
            val mean=power*4.0/(end-i)
            peak=max(peak,mean)
            low=min(low,mean)
        }
        level=(10*log10(max(peak,1e-6)/4194304)).roundToInt()
        floor=if(floor==0.0) max(1.0,low) else .96*floor+.04*max(1.0,min(low,floor*2))
        return peak>floor*10.0.pow(margin/10)
    }
}

class Capture(private val store:Archive, private val setup:Setup, private val rate:Int,
              private val mode:Recording, private val rolling:Boolean=true, private val warning:(String)->Unit):Closeable {
    private data class Block(val start:Long,val data:ByteArray) {
        val end=start+data.size/3
    }
    private class Clip(val id:Long,val start:Long,var until:Long,val out:OutputStream) {
        var end=start
    }
    private val ring=ArrayDeque<Block>()
    private val detector=Burst()
    // Keep gain changes by sample position even in log-only mode and across decoder latency.
    private val gains=ArrayDeque<Pair<Long,Readback>>()
    private fun atGain(pos:Long):Setup {
        val rx=gains.lastOrNull { it.first<=pos }?.second ?: return setup
        return setup.copy(gain=if(rx.mode=="manual")rx.gain.toInt() else null,rxMode=rx.mode,rxDb=rx.gain)
    }
    private var cursor=0L
    private var current:Clip?=null
    private var previous:Clip?=null
    private var disabled=false
    private var free=0L
    private var nextDiskCheck=0L
    private var epoch=0L
    private fun timestamp(pos:Long)=epoch+pos*1000/rate
    private fun finish() {
        val c=current ?: return
        current=null
        previous=c
        try { c.out.close() } finally { store.finish(c.id,(c.end-c.start)*3) }
    }
    private fun protect(action:()->Unit) {
        if(disabled) return
        try { action() } catch(e:Exception) {
            disabled=true
            runCatching { finish() }
            ring.clear()
            warning("IQ 已暂停 · "+(e.message ?: "存储异常"))
        }
    }
    private fun capacity(need:Long)=if(rolling) store.makeRoom(need) else store.quota-store.used()
    private fun append(c:Clip,b:Block) {
        if(b.start<c.end || b.start>=c.until) return
        check(b.start==c.end) { "预录窗口不足" }
        val size=(c.end-c.start)*3
        val need=size+b.data.size
        if(need>free) free=capacity(need)
        check(need<=free) { "配额已满，请检查收藏或调高配额" }
        if(cursor>=nextDiskCheck) {
            check(store.usableSpace>128_000_000L) { "手机可用空间不足" }
            nextDiskCheck=cursor+rate/2
        }
        c.out.write(b.data)
        c.end=b.end
    }
    private fun trigger(at:Long,continuous:Boolean=false):Long {
        val from=if(continuous) at else max(0,at-rate/10)
        val until=if(continuous) at+rate*10L else max(cursor,at+rate*4L/10)
        var c=current
        if(c!=null && (from>c.until || c.end-c.start>=rate*10L)) {
            finish()
            c=null
        }
        if(c==null) {
            val first=ring.firstOrNull { it.end>from } ?: return 0
            check(store.usableSpace>128_000_000L) { "手机可用空间不足" }
            free=capacity(first.data.size.toLong())
            check(free>=first.data.size) { if(rolling) "收藏已占满配额" else "配额已满，已保留现有片段" }
            val id=store.add(timestamp(first.start),atGain(first.start),rate,null,level=detector.level.takeIf { mode==Recording.SIGNAL })
            val out=try { store.output(id) } catch(e:Exception) { store.finish(id,0); throw e }
            c=Clip(id,first.start,until,out)
            current=c
        }
        c.until=max(c.until,until)
        for(b in ring) append(c,b)
        return c.id
    }
    @Synchronized fun push(raw:ByteArray,readback:Readback?=null) {
        if(readback!=null && gains.peekLast()?.second!=readback) {
            gains.addLast(cursor to readback)
            while(gains.size>1 && gains.first.first<cursor-rate*4L) {
                val old=gains.removeFirst()
                if(gains.first.first>cursor-rate*4L) { gains.addFirst(old);break }
            }
        }
        if(cursor==0L) epoch=System.currentTimeMillis()-raw.size/4*1000L/rate
        val pos=cursor
        cursor+=raw.size/4
        if(mode==Recording.LOG || disabled) return
        protect {
            val hit=mode==Recording.SIGNAL && detector.detect(raw)
            val b=Block(pos,Iq12.pack(raw))
            if(mode==Recording.ALL) ring.clear()
            ring.addLast(b)
            while(ring.first.end<=cursor-rate*3L) ring.removeFirst()
            val c=current
            when {
                mode==Recording.ALL && (c==null || pos>=c.until) -> trigger(pos,true)
                hit -> trigger(pos)
                c!=null -> append(c,b)
            }
        }
    }
    @Synchronized fun decoded(raw:String,seconds:Double?) {
        val at=((seconds ?: (cursor.toDouble()/rate))*rate).toLong().coerceIn(0,max(0,cursor-1))
        var id=0L
        if(mode!=Recording.LOG && !disabled) protect {
            val known=listOfNotNull(current,previous).firstOrNull { at>=it.start && at<it.end }
            if(mode==Recording.ALL || known===previous && known!=null) id=known?.id ?: 0L
            else if(ring.isNotEmpty() && at>=ring.first.start) id=trigger(at)
            if(id==0L) warning("部分报文超出预录窗口，无关联 IQ")
        }
        store.add(timestamp(at),atGain(at),rate,raw,id)
    }
    @Synchronized override fun close() { finish(); ring.clear() }
}

// The USB reader hands off whole immutable blocks. Keep SAF opens and writes off the receive path.
// At 4 MS/s the 64-block queue absorbs about half a second of storage latency.
class RawWriter(store:Archive,setup:Setup,input:Int,rolling:Boolean):Closeable {
    private val queue=java.util.concurrent.ArrayBlockingQueue<Pair<ByteArray,Readback?>>(64)
    @Volatile var samples=0L
        private set
    @Volatile var failure=""
        private set
    private val worker=kotlin.concurrent.thread(name="Pluto RAW storage") {
        try {
            Capture(store,setup,input,Recording.ALL,rolling){failure=it}.use { capture ->
                while(true) {
                    val (block,rx)=queue.take()
                    if(block.isEmpty()) break
                    capture.push(block,rx)
                    if(failure.isNotEmpty()) break
                    samples+=block.size/4
                }
            }
        } catch(e:Exception) {
            failure="IQ 写入失败 · ${e.message}"
        }
    }
    fun offer(data:ByteArray,readback:Readback?=null):Boolean {
        while(failure.isEmpty() && worker.isAlive) {
            if(queue.offer(data to readback,100,java.util.concurrent.TimeUnit.MILLISECONDS)) return true
        }
        return false
    }
    override fun close() {
        offer(ByteArray(0))
        worker.join()
    }
}
